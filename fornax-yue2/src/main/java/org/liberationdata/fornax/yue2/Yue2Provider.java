package org.liberationdata.fornax.yue2;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.internal.SongMemory;
import org.liberationdata.fornax.internal.Songs;

import java.util.EnumSet;
import java.util.Set;

/**
 * Songs in-process, through yue2.cpp: with fornax-yue2 on the classpath, {@code Fornax.open()} lists and keeps the
 * catalogue's YuE2 set ({@code yue2}) in the one pool its other engines share, and Fornax4j Server makes songs through
 * it ({@link Songs}), so a song model is found, admitted, loaded, pinned and unloaded as every route's model is. It
 * runs only yue2.cpp's sets: ACE-Step's are fornax-acestep's. {@link InProcessProvider} has the rest: names, downloads,
 * the pool, closing. YuE2's weights are CC BY-NC 4.0: no commercial use of them or of what they make.
 *
 * <p>fornax-api has no song interface yet, so a model opened here has the {@link Capability#SONG} trait and nothing to
 * call it through; an application makes songs with {@link Yue2Model}.
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}.
 */
public final class Yue2Provider extends InProcessProvider implements Songs {
    /** The catalogue engine whose sets this runs. */
    static final String ENGINE = "yue2.cpp";

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new Yue2Provider(shared);
        }
    }

    Yue2Provider(Shared shared) {
        super(shared, EnumSet.of(Capability.SONG), Set.of(ENGINE));
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    /** Kept loaded, as the server keeps every model, with the engine's own sequence limit. */
    @Override protected AutoCloseable load(Found f) {
        return new Yue2Model(f.file("model").toString(), f.file("vae").toString(), true, 0);
    }

    @Override protected void stop(AutoCloseable model) { ((Yue2Model) model).cancel(); }

    private final SongMemory.Sized working =
            new SongMemory.Sized(files -> Yue2Memory.bytes(Yue2Memory.shape(files), Songs.MAX_SECONDS));

    /**
     * What making a song takes besides the files ({@link Yue2Memory}): the KV cache of the model's context, its two
     * halves' activations and the VAE's tile, for the longest song the server makes ({@link Songs#MAX_SECONDS}), from
     * the model's header, read once a file.
     *
     * @throws IllegalStateException if the header lacks what it needs
     */
    @Override protected long extraBytes(Found f) { return working.bytes(f); }

    /**
     * {@inheritDoc}
     *
     * <p>The request is checked first, before the model is looked up or loaded: this provider doesn't rely on the
     * server alone for the bounds its working memory is sized for. {@link Songs#check} names the field past its bound;
     * then the JSON made of it goes through {@link Yue2Model#checked}, the one check of what yue2.cpp will read (which
     * refuses a prompt or lyrics with half a surrogate pair), and the model is sent what that returns.
     *
     * @throws IllegalArgumentException also for a prompt, lyrics or length past {@link Songs}'s bounds, or a request
     *                                  {@link Yue2Model#checked} refuses
     */
    @Override public Audio song(String model, Songs.Request r) {
        String json = checked(r);
        return call(model, Capability.SONG, (Yue2Model m) -> m.generate(json).audio());
    }

    /** {@link #song}'s checks of the request, for a caller that looks the model up first (Fornax4j Server). */
    @Override public void checkRequest(Songs.Request r) { checked(r); }

    /** The request {@link #song} sends, checked: {@link Songs#check}, then {@link Yue2Model#checked}. */
    private static String checked(Songs.Request r) {
        Songs.check(r);
        return Yue2Model.checked(request(r.prompt(), r.lyrics(), r.seconds(), r.seed(), r.steps()));
    }

    /**
     * yue2.cpp's request JSON, for {@code fornax song} and Fornax4j Server alike. Lyrics null: YuE2 writes its own.
     *
     * @param steps the diffusion steps, or null for the engine's own
     */
    public static String request(String style, String lyrics, int seconds, long seed, Integer steps) {
        return "{\"style\": " + Json.quote(style) + ", \"lyrics\": " + Json.quote(lyrics == null ? "" : lyrics)
                + ", \"duration\": " + seconds + ", \"seed\": " + seed + ", \"lm_seed\": " + seed
                + (steps == null ? "" : ", \"steps\": " + steps) + "}";
    }

    /** A YuE2 set: its name and traits, with no capability interface of fornax-api's to call it through yet. */
    static final class Handle extends InProcessProvider.Handle {
        Handle(String id, Set<Capability> traits) { super(id, traits); }
    }
}
