package org.liberationdata.fornax.api;

import java.util.concurrent.CompletableFuture;

/**
 * A model that makes a song from a style and lyrics ({@link Capability#SONG}): a catalogue song set
 * ({@code ace-step-turbo}, {@code ace-step}, {@code yue2}, ...). Thread-safe; one song at a time per model, so calls
 * wait their turn. YuE2's weights are CC BY-NC 4.0: no commercial use of them or of what they make.
 */
public interface SongMaker extends Model {

    /** A 30-second song in this style, with the set's own lyrics and steps and a random seed ({@link SongRequest#of}). */
    default Song song(String prompt) { return song(SongRequest.of(prompt)); }

    /**
     * The song asked for. It takes minutes, more on a CPU: {@link #songAsync} doesn't hold the calling thread.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for a blank prompt, one of more than 2048
     *         characters or with a NUL in it, lyrics of more than 8192 characters or with a NUL in them, a length
     *         outside 1 to 600 seconds, a seed outside 0 to 4294967295, or steps outside 1 to 100; and, before the
     *         model loads (by a server, once sent), for a request its engine refuses
     * @throws ContextFullException for a prompt and lyrics longer than the context of the set's lyric LM, which they
     *         share with what it writes and the song's own tokens: its message names that context, in tokens, and what
     *         the song's length takes of it. Shorter lyrics, or a shorter song, fit
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with something that isn't a song (a WAV and
     *         its seed)
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Song song(SongRequest request);

    /**
     * {@link #song(SongRequest)}, off the calling thread. The future fails as {@link #song} does, with the exception
     * itself rather than a wrapper.
     *
     * <p>Cancelling the future stops the song in-process, between the engine's steps. On a Fornax4j Server it stops the
     * wait and hangs up, but the server goes on making the song until it is done: a reply that isn't streamed writes
     * nothing until then, so the server can't tell that its client has gone.
     */
    CompletableFuture<Song> songAsync(SongRequest request);
}
