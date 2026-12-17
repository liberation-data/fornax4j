package org.fornax4j.acestep;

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
import org.fornax4j.internal.Songs;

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
public final class AceStepModel implements FailableModel, GpuWork {
    /** resolvedRequestJson is the request after the LM filled in metadata, lyrics and seeds. */
    public record Result(Audio audio, String resolvedRequestJson) {}

    /**
     * The most UTF-16 units a request's {@code caption} may have: the longest {@code prompt} Fornax4j Server takes,
     * which the ACE-Step provider sizes the text encoder's working memory for. The encoder reads the caption whole,
     * its working memory growing with the square of its length in tokens: at most 6144 here, as byte-level BPE gives
     * at most 3 tokens per UTF-16 unit. A song's description is a few hundred.
     */
    public static final int MAX_CAPTION = Songs.MAX_PROMPT;

    /**
     * The most UTF-16 units a request's {@code lyrics} may have: a long song's words several times over, as Fornax4j
     * Server takes them. The lyric encoder reads them whole, its mask growing with the square of their length in
     * tokens: about 24,600 at most here, a mask of about 1.2 GB.
     */
    public static final int MAX_LYRICS = Songs.MAX_LYRICS;

    /** The audio codes a second of song holds: acestep.cpp's 5 Hz codes, each for 5 of its 25 Hz latent frames. */
    static final int CODES_PER_SECOND = 5;

    /**
     * The most audio codes a request's {@code audio_codes} may hold: the longest song's ({@link Songs#MAX_SECONDS}, the
     * most acestep.cpp's latents hold) at 5 a second. The engine sizes the song by the codes rather than the
     * {@code duration} when they are given, and reads each into memory.
     */
    public static final int MAX_AUDIO_CODES = Songs.MAX_SECONDS * CODES_PER_SECOND;

    /**
     * The lyric LM's context, in tokens: acestep.cpp's KV cache for it, whichever LM a set has (4B, 1.7B or 0.6B), which
     * no request or load changes. One song's LM work shares it: the prompt it reads (the caption and lyrics, in the LM's
     * own tokens, in its template), the plan it writes from them, then the song's audio codes, up to 5 a second and
     * {@link #CODES_MARGIN} more. A call that doesn't fit throws a {@link ContextFullException}. A set without the LM has
     * no context.
     */
    public static final int LM_CONTEXT = 8192;

    /** The audio codes past 5 a second acestep.cpp lets its LM write for a song, before it must have ended it. */
    static final int CODES_MARGIN = 100;

    private final SingleModelEngine engine;

    /**
     * fornax_acestep.cpp's return code for {@code lm_context_full}: the prompt, or the song written from it, is longer than the LM's
     * context ({@link #LM_CONTEXT}). A call that gets it throws a {@link ContextFullException}.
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
     *                                  ({@link #LM_CONTEXT})
     * @throws IllegalArgumentException for a request {@link #checked} refuses, before anything reaches the engine; and
     *                                  for another request the engine refuses
     */
    public Result generate(String requestJson) { return result(engine.run(checked(requestJson))); }

    /**
     * Refuses a request whose {@code caption} is longer than {@link #MAX_CAPTION} or whose {@code lyrics} are longer
     * than {@link #MAX_LYRICS}; and what fornax_acestep.cpp refuses once the model is loaded, before it runs (its
     * {@code bad_request}), in its order, with its messages, each value read as acestep.cpp reads it
     * (AceStepModelTest.everyRefusalTheShimMakesIsMirrored pins the two together):
     * <ul>
     *   <li>a {@code duration} that, as a float, isn't finite or is over {@link Songs#MAX_SECONDS} seconds;</li>
     *   <li>an {@code audio_codes} of more than {@link #MAX_AUDIO_CODES} codes, counted as acestep.cpp counts them
     *   ({@link #audioCodes});</li>
     *   <li>a {@code duration} over 0 and, as a float, under 0.04 seconds (0 leaves it to the engine);</li>
     *   <li>an {@code lm_temperature}, {@code lm_top_p} or {@code lm_cfg_scale}, or a {@code guidance_scale},
     *   {@code shift}, {@code latent_shift} or {@code latent_rescale}, that, as a float, isn't finite (1e39).</li>
     * </ul>
     * A value of a type acestep.cpp ignores (a caption that isn't a string, a number field that isn't a number) this
     * ignores too.
     *
     * @param request the request, parsed (each key once: acestep.cpp reads a key's first value)
     * @throws IllegalArgumentException naming the field
     */
    private static void checkBounds(Map<?, ?> request) {
        if (request.get("caption") instanceof String s && s.length() > MAX_CAPTION)
            throw new IllegalArgumentException("caption can be at most " + MAX_CAPTION + " characters, not " + s.length());
        if (request.get("lyrics") instanceof String s && s.length() > MAX_LYRICS)
            throw new IllegalArgumentException("lyrics can be at most " + MAX_LYRICS + " characters, not " + s.length());
        Float duration = asFloat(request.get("duration"));
        if (duration != null && (!Float.isFinite(duration) || duration > Songs.MAX_SECONDS))
            throw new IllegalArgumentException("duration must be at most " + Songs.MAX_SECONDS + " seconds (0 leaves it to the engine)");
        if (request.get("audio_codes") instanceof String s && audioCodes(s) > MAX_AUDIO_CODES)
            throw new IllegalArgumentException("audio_codes can hold at most " + MAX_AUDIO_CODES + " codes ("
                    + Songs.MAX_SECONDS + " seconds at " + CODES_PER_SECOND + " a second)");
        if (duration != null && duration > 0 && duration < 0.04f)
            throw new IllegalArgumentException("duration must be at least 0.04 seconds (0 leaves it to the engine)");
        if (!finite(request, LM_FLOATS)) throw new IllegalArgumentException("lm_temperature, lm_top_p and lm_cfg_scale must be numbers");
        if (!finite(request, DIT_FLOATS))
            throw new IllegalArgumentException("guidance_scale, shift, latent_shift and latent_rescale must be numbers");
    }

    /** The LM's numbers acestep.cpp reads as floats, which fornax_acestep.cpp refuses together unless finite. */
    private static final List<String> LM_FLOATS = List.of("lm_temperature", "lm_top_p", "lm_cfg_scale");

    /** The DiT's numbers acestep.cpp reads as floats, which fornax_acestep.cpp refuses together unless finite. */
    private static final List<String> DIT_FLOATS = List.of("guidance_scale", "shift", "latent_shift", "latent_rescale");

    /** Whether each of keys that is a number is finite as acestep.cpp reads it. */
    private static boolean finite(Map<?, ?> request, List<String> keys) {
        for (String key : keys) {
            Float f = asFloat(request.get(key));
            if (f != null && !Float.isFinite(f)) return false;
        }
        return true;
    }

    /** A number as acestep.cpp reads it, {@code (float) yyjson_get_num}: a double, then a float (past its range, infinite). */
    private static Float asFloat(Object v) { return v instanceof Number n ? (float) n.doubleValue() : null; }

    /**
     * The audio codes acestep.cpp reads from {@code audio_codes} (its {@code parse_csv}): values separated by commas and
     * spaces, each an optional {@code -} and ASCII digits that fit an int ({@code std::from_chars}), up to the first
     * that isn't one, which ends the list. No other character separates them: a tab, a newline or a {@code +} ends it.
     */
    static int audioCodes(String csv) {
        int n = 0, i = 0, len = csv.length();
        while (i < len) {
            while (i < len && (csv.charAt(i) == ',' || csv.charAt(i) == ' ')) i++;
            if (i == len) break;
            int digits = csv.charAt(i) == '-' ? i + 1 : i, end = digits;
            while (end < len && csv.charAt(end) >= '0' && csv.charAt(end) <= '9') end++;
            if (end == digits || !fitsAnInt(csv, digits > i, digits, end)) break;
            n++;
            i = end;
        }
        return n;
    }

    /** Whether the digits [digits, end), negated when negative, are a value an int holds. */
    private static boolean fitsAnInt(String csv, boolean negative, int digits, int end) {
        while (digits < end - 1 && csv.charAt(digits) == '0') digits++;   // leading zeros, which from_chars reads too
        if (end - digits > 10) return false;
        long v = Long.parseLong(csv, digits, end, 10);
        return negative ? -v >= Integer.MIN_VALUE : v <= Integer.MAX_VALUE;
    }

    /**
     * The request as the engine is to read it, or an {@link IllegalArgumentException} saying why the engine mustn't
     * read it: the one check of what acestep.cpp will read. The request is parsed ({@link EngineRequest}: one that
     * isn't a JSON object, has a number too large for a double or half a surrogate pair is refused, as acestep.cpp's
     * yyjson refuses each, as {@code malformed request JSON} and why, the words fornax_acestep.cpp has for it), its
     * bounds checked (a {@code caption} past {@link #MAX_CAPTION}, {@code lyrics} past
     * {@link #MAX_LYRICS}, {@code audio_codes} past {@link #MAX_AUDIO_CODES}, a number the engine refuses: see
     * {@link #checkBounds}), and written again, so that the engine
     * reads what was checked here: each key once, as acestep.cpp reads the first and the parser here the last.
     *
     * <p>{@link #generate} and {@link #generateAsync} call it on every request. A caller that would do something costly
     * first (look a model up, download or load one, start an HTTP reply) calls it before that, on the exact request it
     * will send, and sends the string this returns. Checks of single fields (fornax-core's {@code Songs}, a route's
     * own) are there only to name the field in a 400; they are never the only check, as only this one knows every way
     * acestep.cpp's reading can go wrong, and a refusal added here reaches every caller.
     *
     * @param requestJson acestep.cpp's request JSON
     * @return the request to send the engine: a JSON object, each key once, with the values checked
     * @throws IllegalArgumentException naming what is wrong, or the field past its bound
     */
    public static String checked(String requestJson) {
        Map<String, Object> request = EngineRequest.parse(requestJson);   // "malformed request JSON: " and why, fornax_acestep.cpp's words
        checkBounds(request);
        return EngineRequest.write(request);
    }

    private static Result result(SingleModelEngine.Output out) { return new Result(out.audio(), out.json()); }

    /** Whether a computation in this model failed part-way, so that every call throws ModelFailedException. */
    @Override public boolean failed() { return engine.failed(); }

    @Override public String failure() { return engine.failure(); }

    @Override public boolean keepsMemory() { return engine.keepsMemory(); }

    /** False for a CPU build: its runs take no turn of the GPU's gate ({@link SingleModelEngine#onGpu}). */
    @Override public boolean onGpu() { return engine.onGpu(); }

    /**
     * Its runs yield to more urgent GPU work at each LM token, DiT step and VAE tile: the provider binds its call's
     * turn here, for the engine's checkpoints ({@link SingleModelEngine#bindTurn}).
     */
    @Override public void bindTurn(GpuGate.Turn turn) { engine.bindTurn(turn); }

    /**
     * Frees the model. Idempotent, and safe while a call is in flight on another thread: it cancels that call, fails
     * queued async calls with a CancellationException, waits for the call to return, then frees.
     */
    @Override public void close() { engine.close(); }
}
