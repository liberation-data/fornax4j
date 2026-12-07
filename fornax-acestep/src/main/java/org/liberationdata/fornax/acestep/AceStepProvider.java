package org.liberationdata.fornax.acestep;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.internal.SongMemory;
import org.liberationdata.fornax.internal.Songs;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;

/**
 * Songs in-process, through acestep.cpp: with fornax-acestep on the classpath, {@code Fornax.open()} lists and keeps the
 * catalogue's ACE-Step sets ({@code ace-step-turbo}, {@code ace-step}, ...) in the one pool its other engines share,
 * and Fornax4j Server makes songs through it ({@link Songs}), so a song model is found, admitted, loaded, pinned and
 * unloaded as every route's model is. It runs only acestep.cpp's sets: YuE2's are fornax-yue2's. {@link InProcessProvider}
 * has the rest: names, downloads, the pool, closing.
 *
 * <p>fornax-api has no song interface yet, so a model opened here has the {@link Capability#SONG} trait and nothing to
 * call it through; an application makes songs with {@link AceStepModel}.
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}.
 */
public final class AceStepProvider extends InProcessProvider implements Songs {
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
        super(shared, EnumSet.of(Capability.SONG), Set.of(ENGINE));
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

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
     * {@inheritDoc}
     *
     * <p>The request is checked first ({@link Songs#check}), before the model is looked up or loaded: this provider
     * doesn't rely on the server alone for the bounds its working memory is sized for.
     *
     * @throws IllegalArgumentException also for a prompt, lyrics or length past {@link Songs}'s bounds
     */
    @Override public Audio song(String model, Songs.Request r) {
        Songs.check(r);
        // a name that is no catalogue set is refused by call(), as songs take sets alone, before json is used
        String json = ModelCatalog.byName(model).map(set -> request(set, r.prompt(), r.lyrics(), r.seconds(), r.seed(), r.steps()))
                .orElse(null);
        return call(model, Capability.SONG, (AceStepModel m) -> m.generate(json).audio());
    }

    /**
     * acestep.cpp's request JSON, for {@code fornax song} and Fornax4j Server alike. Lyrics null: the set's lyric LM
     * writes them where it has one ({@code ace-step}, {@code ace-step-xl}); a set without one makes an instrumental.
     *
     * @param set   the ACE-Step set it is for
     * @param steps the diffusion steps, or null for {@link #STEPS}
     */
    public static String request(ModelSet set, String caption, String lyrics, int seconds, long seed, Integer steps) {
        String words = lyrics != null ? lyrics : set.part("lm").isPresent() ? "" : "[Instrumental]";   // "": the LM writes them
        return "{\"caption\": " + Json.quote(caption) + ", \"lyrics\": " + Json.quote(words) + ", \"duration\": " + seconds
                + ", \"seed\": " + seed + ", \"lm_seed\": " + seed + ", \"inference_steps\": " + (steps == null ? STEPS : steps)
                + ", \"guidance_scale\": 1.0, \"shift\": 3.0}";
    }

    /** An ACE-Step set: its name and traits, with no capability interface of fornax-api's to call it through yet. */
    static final class Handle extends InProcessProvider.Handle {
        Handle(String id, Set<Capability> traits) { super(id, traits); }
    }
}
