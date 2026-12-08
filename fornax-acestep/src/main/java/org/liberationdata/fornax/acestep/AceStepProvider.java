package org.liberationdata.fornax.acestep;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.internal.SongMemory;
import org.liberationdata.fornax.internal.SongProvider;
import org.liberationdata.fornax.internal.Songs;

import java.nio.file.Path;
import java.util.Set;

/**
 * Songs in-process, through acestep.cpp: with fornax-acestep on the classpath, {@code Fornax.open()} lists and keeps the
 * catalogue's ACE-Step sets ({@code ace-step-turbo}, {@code ace-step}, ...) in the one pool its other engines share,
 * and runs them as fornax-api's {@link org.liberationdata.fornax.api.SongMaker}; Fornax4j Server makes songs through it
 * too ({@link Songs}), so a song model is found, admitted, loaded, pinned and unloaded as every route's model is. It
 * runs only acestep.cpp's sets: YuE2's are fornax-yue2's. {@link SongProvider} has the song's call and handle, and
 * {@link InProcessProvider} the rest: names, downloads, the pool, closing.
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}.
 */
public final class AceStepProvider extends SongProvider<AceStepModel> {
    /** The catalogue engine whose sets this runs. */
    static final String ENGINE = "acestep.cpp";
    /** The diffusion steps a request that names none takes: the turbo DiT's, which every catalogue set has. */
    static final int STEPS = 8;

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new AceStepProvider(shared);
        }
    }

    AceStepProvider(Shared shared) {
        super(shared, Set.of(ENGINE));
    }

    /** Kept loaded, as the server keeps every model: the lyric LM only where the set has one ({@code ace-step}). */
    @Override protected AutoCloseable load(Found f) {
        Path lm = f.files().get("lm");
        return new AceStepModel(lm == null ? null : lm.toString(), f.file("text_encoder").toString(), f.file("dit").toString(),
                f.file("vae").toString(), true);
    }

    @Override protected void stop(AutoCloseable model) { ((AceStepModel) model).cancel(); }

    private final SongMemory.Sized working =
            new SongMemory.Sized(files -> AceStepMemory.largest(AceStepMemory.shape(files)));

    /**
     * What making a song takes besides the files ({@link AceStepMemory}): the lyric LM's KV cache and buffers, the text
     * encoder's activations for the longest caption ({@link Songs#MAX_PROMPT}), the lyric encoder's for the longest
     * lyrics ({@link Songs#MAX_LYRICS}, or the LM's context), the DiT's activations, its attention masks (over the song,
     * and over the song by the lyrics and the caption) and the tensors its graph keeps, and the VAE's tile, for the
     * longest song the server makes ({@link Songs#MAX_SECONDS}), from the files' headers, read once a file.
     *
     * @throws IllegalStateException if a header lacks what it needs
     */
    @Override protected long extraBytes(Found f) { return working.bytes(f); }

    /**
     * {@link Songs#check} names the field past its bound; then the JSON made of it goes through
     * {@link AceStepModel#checked}, the one check of what acestep.cpp will read (which refuses a prompt or lyrics with
     * half a surrogate pair), and the model is sent what that returns. A name that is no catalogue set has its request
     * checked all the same (as for a set without the lyric LM), though the lookup then refuses it.
     *
     * @throws IllegalArgumentException for a prompt, lyrics or length past {@link Songs}'s bounds, or a request
     *                                  {@link AceStepModel#checked} refuses
     */
    @Override protected String checked(String model, Songs.Request r) {
        return checked(ModelCatalog.byName(model).flatMap(set -> set.part("lm")).isPresent(), r);
    }

    @Override protected Audio generate(AceStepModel m, String json) { return m.generate(json).audio(); }

    /** The lyric LM's context ({@link AceStepModel#LM_CONTEXT}) and what shares it, for the request's length. */
    @Override protected String contextLimit(Songs.Request r) { return contextLimit(r.seconds()); }

    /**
     * The lyric LM's context ({@link AceStepModel#LM_CONTEXT}) and what shares it, the audio codes of a song this many
     * seconds long among them: what a refusal for a request it can't hold names.
     */
    static String contextLimit(int seconds) {
        return "ACE-Step's lyric LM has a context of " + AceStepModel.LM_CONTEXT + " tokens, shared by the prompt and "
                + "lyrics, the plan it writes and the song's audio codes, up to " + AceStepModel.CODES_PER_SECOND
                + " a second and " + AceStepModel.CODES_MARGIN + " more (" + (seconds * AceStepModel.CODES_PER_SECOND
                + AceStepModel.CODES_MARGIN) + " for " + seconds + " seconds): shorten the lyrics or the prompt, or ask "
                + "for a shorter song";
    }

    /**
     * {@link #checked}'s checks of the request, for a caller that looks the model up first (Fornax4j Server). With no set
     * named, lyrics null are checked as a set without the lyric LM writes them ({@code [Instrumental]}, where one with
     * it writes {@code ""}): the one way two sets' requests differ, and {@link AceStepModel#checked} takes both.
     */
    @Override public void checkRequest(Songs.Request r) { checked(false, r); }

    /**
     * The request {@link #checked} gives, checked: {@link Songs#check}, then {@link AceStepModel#checked}.
     *
     * @param lm whether the set has the lyric LM, which writes the lyrics when there are none
     */
    private static String checked(boolean lm, Songs.Request r) {
        Songs.check(r);
        return AceStepModel.checked(request(lm, r.prompt(), r.lyrics(), r.seconds(), r.seed(), r.steps()));
    }

    /**
     * acestep.cpp's request JSON, for {@code fornax song} and Fornax4j Server alike. Lyrics null: the set's lyric LM
     * writes them where it has one ({@code ace-step}, {@code ace-step-xl}); a set without one makes an instrumental.
     *
     * @param set   the ACE-Step set it is for
     * @param steps the diffusion steps, or null for {@link #STEPS}
     */
    public static String request(ModelSet set, String caption, String lyrics, int seconds, long seed, Integer steps) {
        return request(set.part("lm").isPresent(), caption, lyrics, seconds, seed, steps);
    }

    /** {@link #request(ModelSet, String, String, int, long, Integer)} for a set with the lyric LM or without. */
    private static String request(boolean lm, String caption, String lyrics, int seconds, long seed, Integer steps) {
        String words = lyrics != null ? lyrics : lm ? "" : "[Instrumental]";   // "": the LM writes them
        return "{\"caption\": " + Json.quote(caption) + ", \"lyrics\": " + Json.quote(words) + ", \"duration\": " + seconds
                + ", \"seed\": " + seed + ", \"lm_seed\": " + seed + ", \"inference_steps\": " + (steps == null ? STEPS : steps)
                + ", \"guidance_scale\": 1.0, \"shift\": 3.0}";
    }

}
