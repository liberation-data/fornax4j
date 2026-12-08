package org.liberationdata.fornax.internal;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.ContextFullException;
import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.Song;
import org.liberationdata.fornax.api.SongMaker;
import org.liberationdata.fornax.api.SongRequest;

import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * A song engine's in-process provider (fornax-acestep's, fornax-yue2's), but for its engine: a song is the engine's
 * checked request JSON ({@link #checked}) generated on the loaded model ({@link #generate}), for Fornax4j Server's
 * {@link Songs} and for fornax-api's {@link SongMaker} alike, whose handle ({@link Handle}) this gives every model it
 * opens. Each engine's provider is then how it loads, checks and generates.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the song engines are other
 * modules. Don't build on it: it may change or go in any release.
 *
 * @param <M> the engine's model, as {@link #load} gives it
 */
public abstract class SongProvider<M extends AutoCloseable> extends InProcessProvider implements Songs {

    /** A provider of songs, for the sets of these catalogue engines ({@link Songs#engines}). */
    protected SongProvider(Shared shared, Set<String> engines) {
        super(shared, EnumSet.of(Capability.SONG), engines);
    }

    /**
     * The request as the engine reads it, checked, before the model is looked up or loaded: {@link Songs#check}, then the
     * engine's own one check of what it will read.
     *
     * @param model the set's name, as the request names it (a name that is no catalogue set has its request checked all
     *              the same; the lookup then refuses it)
     * @throws IllegalArgumentException for a request the checks refuse
     */
    protected abstract String checked(String model, Songs.Request request);

    /** The song the loaded model makes of the checked request ({@link #checked}), as the engine gives it. */
    protected abstract Audio generate(M model, String json);

    /**
     * The limit a request its engine's language model can't hold ran into, for the refusal to name in units a caller
     * can act on: the LM's context in tokens, what shares it (the prompt and lyrics, what the LM writes, the song's
     * tokens at so many a second, for this request's length), and what to shorten. The engine's own reason says only
     * that it didn't fit.
     */
    protected abstract String contextLimit(Songs.Request request);

    /**
     * {@inheritDoc}
     *
     * <p>The request is checked first ({@link #checked}), before the model is looked up or loaded: this provider doesn't
     * rely on the server alone for the bounds its working memory is sized for. A request the engine's language model
     * can't hold throws a {@link ContextFullException} with the engine's reason and the limit ({@link #contextLimit}).
     */
    @Override public final Audio song(String model, Songs.Request request) {
        String json = checked(model, request);
        return call(model, Capability.SONG, (M m) -> made(m, json, request));
    }

    /** {@link #generate}, a {@link ContextFullException} naming the limit it ran into ({@link #contextLimit}). */
    private Audio made(M model, String json, Songs.Request request) {
        try { return generate(model, json); }
        catch (ContextFullException full) {
            throw new ContextFullException(full.getMessage() + ": " + contextLimit(request), full);
        }
    }

    @Override protected final Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    /** A song set as a {@link SongMaker}: its traits say whether it may be used as one. */
    protected final class Handle extends InProcessProvider.Handle implements SongMaker {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public Song song(SongRequest request) {
            need(Capability.SONG);
            return SongProvider.this.song(id(), request);
        }

        /** Cancelling the future stops the engine, between its steps ({@link InProcessProvider#callAsyncStopping}). */
        @Override public CompletableFuture<Song> songAsync(SongRequest request) {
            need(Capability.SONG);
            Songs.Request r = Songs.Request.of(request);
            String json = checked(id(), r);
            return callAsyncStopping(id(), Capability.SONG, (M m) -> new Song(made(m, json, r).track(), r.seed()));
        }
    }
}
