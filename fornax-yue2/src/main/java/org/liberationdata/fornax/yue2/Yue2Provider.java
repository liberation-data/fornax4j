package org.liberationdata.fornax.yue2;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.internal.SongMemory;
import org.liberationdata.fornax.internal.SongProvider;
import org.liberationdata.fornax.internal.Songs;

import java.util.Set;

/**
 * Songs in-process, through yue2.cpp: with fornax-yue2 on the classpath, {@code Fornax.open()} lists and keeps the
 * catalogue's YuE2 set ({@code yue2}) in the one pool its other engines share, and runs it as fornax-api's
 * {@link org.liberationdata.fornax.api.SongMaker}; Fornax4j Server makes songs through it too ({@link Songs}), so a
 * song model is found, admitted, loaded, pinned and unloaded as every route's model is. It runs only yue2.cpp's sets:
 * ACE-Step's are fornax-acestep's. {@link SongProvider} has the song's call and handle, and {@link InProcessProvider} the
 * rest: names, downloads, the pool, closing. YuE2's weights are CC BY-NC 4.0: no commercial use of them or of what they
 * make.
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}.
 */
public final class Yue2Provider extends SongProvider<Yue2Model> {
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
        super(shared, Set.of(ENGINE));
    }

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
     * {@link Songs#check} names the field past its bound; then the JSON made of it goes through {@link Yue2Model#checked},
     * the one check of what yue2.cpp will read (which refuses a prompt or lyrics with half a surrogate pair), and the
     * model is sent what that returns.
     *
     * @throws IllegalArgumentException for a prompt, lyrics or length past {@link Songs}'s bounds, or a request
     *                                  {@link Yue2Model#checked} refuses
     */
    @Override protected String checked(String model, Songs.Request r) { return checked(r); }

    @Override protected Audio generate(Yue2Model m, String json) { return m.generate(json).audio(); }

    /** The LM's context ({@link Yue2Model#LM_CONTEXT}) and what shares it, for the request's length. */
    @Override protected String contextLimit(Songs.Request r) { return contextLimit(r.seconds()); }

    /**
     * The LM's context ({@link Yue2Model#LM_CONTEXT}) and what shares it, the semantic frames of a song this many seconds
     * long among them ({@link #frames}): what a refusal for a request it can't hold names.
     */
    static String contextLimit(int seconds) {
        return "YuE2's LM has a context of " + Yue2Model.LM_CONTEXT + " tokens, shared by the prompt and lyrics, the score "
                + "it writes (up to " + Yue2Model.SCORE_TOKENS + " tokens) and the song's semantic frames, "
                + Yue2Model.FRAMES_PER_SECOND + " a second (" + frames(seconds) + " for " + seconds + " seconds"
                + "): shorten the lyrics or the prompt, or ask for a shorter song";
    }

    /**
     * The semantic frames a song this many seconds long has room for: its length's, 25 a second. yue2.cpp's default
     * budget is {@link Yue2Model#SONG_FRAMES} (360 seconds), which a request's duration lowers but never raises, so
     * {@link #request} raises it for a longer song, up to {@link Songs#MAX_SECONDS} (#587).
     */
    static int frames(int seconds) {
        return seconds * Yue2Model.FRAMES_PER_SECOND;
    }

    /** {@link #checked}'s checks of the request, for a caller that looks the model up first (Fornax4j Server). */
    @Override public void checkRequest(Songs.Request r) { checked(r); }

    /** The request {@link #checked} gives, checked: {@link Songs#check}, then {@link Yue2Model#checked}. */
    private static String checked(Songs.Request r) {
        Songs.check(r);
        return Yue2Model.checked(request(r.prompt(), r.lyrics(), r.seconds(), r.seed(), r.steps()));
    }

    /**
     * yue2.cpp's request JSON, for {@code fornax song} and Fornax4j Server alike. Lyrics null: YuE2 writes its own. A
     * song over 360 seconds raises yue2.cpp's frame budget to its length ({@link #frames}), which the duration alone
     * can't, up to {@link Songs#MAX_SECONDS}'s: what its working memory and the LM's context are sized for. The server and
     * {@code fornax song} refuse a longer song first; one past it here gets that budget, and yue2.cpp's own check of its
     * duration.
     *
     * @param steps the diffusion steps, or null for the engine's own
     */
    public static String request(String style, String lyrics, int seconds, long seed, Integer steps) {
        int frames = frames(Math.min(seconds, Songs.MAX_SECONDS));
        return "{\"style\": " + Json.quote(style) + ", \"lyrics\": " + Json.quote(lyrics == null ? "" : lyrics)
                + ", \"duration\": " + seconds + ", \"seed\": " + seed + ", \"lm_seed\": " + seed
                + (frames > Yue2Model.SONG_FRAMES ? ", \"semantic_sampling\": {\"max_tokens\": " + frames + "}" : "")
                + (steps == null ? "" : ", \"steps\": " + steps) + "}";
    }

}
