package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * What song to make ({@link SongMaker#song(SongRequest)}): its style and, as a Fornax4j Server's
 * {@code /v1/audio/songs} takes them, its lyrics, length, seed and steps. {@link #of} gives the server's defaults: the
 * set's own lyrics, 30 seconds, a random seed and the set's own steps.
 *
 * <p>The values are checked when it is sent, before anything is sent or loaded, as a server checks them, so the two
 * refuse a request alike: see {@link SongMaker#song(SongRequest)}.
 *
 * @param prompt  the song's style: its genre, mood, instruments, voice; at most 2048 characters
 * @param lyrics  the words to sing, at most 8192 characters, or null for the set's own: its lyric LM writes them where
 *                it has one ({@code ace-step}, {@code yue2}), else it makes an instrumental
 * @param seconds how long the song is, from 1 to 600
 * @param seed    the seed, from 0 to 4294967295 (the engines seed with 32 bits), or null for a random one; the same
 *                seed and request make the same song
 * @param steps   the diffusion steps, from 1 to 100, or null for the set's own
 */
public record SongRequest(String prompt, String lyrics, int seconds, Long seed, Integer steps) {
    /** How long a song is when a request doesn't say: as a Fornax4j Server's and {@code fornax song}'s. */
    public static final int SECONDS = 30;

    public SongRequest {
        Objects.requireNonNull(prompt, "prompt");
    }

    /** A 30-second song in this style, with the set's own lyrics and steps and a random seed. */
    public static SongRequest of(String prompt) { return new SongRequest(prompt, null, SECONDS, null, null); }

    public SongRequest withLyrics(String lyrics) { return new SongRequest(prompt, lyrics, seconds, seed, steps); }

    public SongRequest withSeconds(int seconds) { return new SongRequest(prompt, lyrics, seconds, seed, steps); }

    public SongRequest withSeed(long seed) { return new SongRequest(prompt, lyrics, seconds, seed, steps); }

    public SongRequest withSteps(int steps) { return new SongRequest(prompt, lyrics, seconds, seed, steps); }
}
