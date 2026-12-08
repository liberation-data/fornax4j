package org.liberationdata.fornax.internal;

import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.api.Song;
import org.liberationdata.fornax.api.SongRequest;
import org.liberationdata.fornax.api.internal.Requests;

import java.util.Set;

/**
 * Songs made by a song engine's in-process provider (fornax-acestep's, fornax-yue2's), for Fornax4j Server's
 * {@code /v1/audio/songs}, on that provider's pool and {@code close()}: the server reaches every engine through a
 * provider, so that its models load, unload and are pinned as every route's are; and fornax-api's
 * {@link org.liberationdata.fornax.api.SongMaker} in-process, through {@link #song(String, SongRequest)}
 * ({@link SongProvider}'s handles).
 *
 * <p>Here, in fornax-core, as two engine modules implement it and the server calls both: neither depends on the other.
 *
 * <p>Its checks ({@link #check}, {@link #checkPrompt}, {@link #checkLyrics}) are of single fields, there so that a
 * refusal names its field (a 400 on {@code prompt}); they are fornax-api's ({@link Requests#song}), so that its client
 * refuses a song as a server and the providers do. They are never the only check of a request: an engine's own check
 * of what its engine will read ({@code AceStepModel.checked}, {@code Yue2Model.checked}) is, and a caller runs it too, on
 * the request it sends, before anything costly (a lookup, a download, a load, a reply).
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the server and the engine
 * modules are other modules. Don't build on it: it may change or go in any release. Applications make songs with
 * fornax-api's {@code SongMaker}, or with {@code AceStepModel} or {@code Yue2Model}.
 */
public interface Songs {

    /** The longest song a request asks for, in seconds: {@link Requests#MAX_SONG_SECONDS}. */
    int MAX_SECONDS = Requests.MAX_SONG_SECONDS;

    /** The most lyrics a request takes, in characters: {@link Requests#MAX_LYRICS}. */
    int MAX_LYRICS = Requests.MAX_LYRICS;

    /** The longest {@code prompt} a request takes, in characters: {@link Requests#MAX_SONG_PROMPT}. */
    int MAX_PROMPT = Requests.MAX_SONG_PROMPT;

    /**
     * Refuses a request past the bounds a set's working memory is sized for: a {@link Request#prompt} that
     * {@link #checkPrompt} refuses, {@link Request#lyrics} that {@link #checkLyrics} refuses, or {@link Request#seconds}
     * outside 1 to {@link #MAX_SECONDS}. The song providers call it before they look a model up, so that their songs
     * don't rely on the server alone for these bounds; the server checks the prompt and lyrics with the same
     * {@link #checkPrompt} and {@link #checkLyrics}, and the duration as it reads it.
     *
     * @throws IllegalArgumentException naming the first value past its bound, worded as the server's 400 is
     */
    static void check(Request r) {
        checkPrompt(r.prompt());
        checkLyrics(r.lyrics());
        Requests.songSeconds(r.seconds());   // named as the server's field, duration, as Requests' messages are
    }

    /**
     * Refuses what {@link Requests#prompt} refuses (a blank prompt, or one with a NUL in it), or a prompt longer than
     * {@link #MAX_PROMPT}.
     *
     * @throws IllegalArgumentException {@link Requests#prompt}'s, or "prompt can be at most 2048 characters"
     */
    static void checkPrompt(String prompt) { Requests.songPrompt(prompt); }

    /**
     * Refuses lyrics longer than {@link #MAX_LYRICS}, or with a NUL in them, as the prompt is refused; null, the set's
     * own, is taken.
     *
     * @throws IllegalArgumentException "lyrics can be at most 8192 characters", or "lyrics has a NUL character in it"
     */
    static void checkLyrics(String lyrics) { Requests.lyrics(lyrics); }

    /**
     * What a song is asked for, checked by the server and by the song providers ({@link #check}).
     *
     * @param prompt  the song's style: its genre, mood, instruments, voice (ACE-Step's caption, YuE2's style)
     * @param lyrics  the words to sing, or null for the set's own: its lyric LM writes them where it has one, else it
     *                makes an instrumental
     * @param seconds how long the song is
     * @param seed    the seed, for the same song again
     * @param steps   the diffusion steps, or null for the set's own
     */
    record Request(String prompt, String lyrics, int seconds, long seed, Integer steps) {
        /**
         * fornax-api's request, checked as a server checks it ({@link Requests#song}), with a random seed where it names
         * none, as a server picks one ({@link Requests#randomSongSeed}).
         *
         * @throws IllegalArgumentException for the first value refused
         */
        public static Request of(SongRequest r) {
            Requests.song(r);
            return new Request(r.prompt(), r.lyrics(), r.seconds(), r.seed() != null ? r.seed() : Requests.randomSongSeed(),
                    r.steps());
        }
    }

    /**
     * The catalogue engines ({@code ModelSet.engine()}) whose sets this makes songs with, the server picking the
     * provider by these; empty for every engine's. An {@code InProcessProvider} has it already, as it was made with.
     */
    Set<String> engines();

    /**
     * Throws as {@link #song} would for the request itself, before anything is looked up, downloaded or loaded: for a
     * caller that does one of those before it calls {@link #song} (Fornax4j Server finds the set, downloading it, and
     * waits its turn). Nothing by default; ACE-Step's and YuE2's run their engine's one check of the request
     * ({@code AceStepModel.checked}, {@code Yue2Model.checked}).
     *
     * @throws IllegalArgumentException as {@link #song} throws it for this request
     */
    default void checkRequest(Request request) {}

    /**
     * The song the model by this name makes for the request, as the engine gives it (48 kHz stereo).
     *
     * @throws IllegalArgumentException as the provider's calls throw: {@code ModelRefusedException} for a model the
     *                                  lookup refuses (another kind, another engine's set), {@code UnknownModelException}
     *                                  for one not here; the engine's for a request it refuses,
     *                                  {@code ContextFullException} for a prompt and lyrics its LM's context can't hold
     * @throws IllegalStateException    "this Fornax is closed", once the provider is closed or it cut the call off
     */
    Audio song(String model, Request request);

    /**
     * fornax-api's song in-process: the request checked and given its seed ({@link Request#of}), then {@link #song}'s,
     * handed back through the WAV a server sends ({@link Audio#track}) with the seed it was made with.
     *
     * @throws IllegalArgumentException as {@link Request#of} and {@link #song} throw
     */
    default Song song(String model, SongRequest request) {
        Request r = Request.of(request);
        return new Song(song(model, r).track(), r.seed());
    }
}
