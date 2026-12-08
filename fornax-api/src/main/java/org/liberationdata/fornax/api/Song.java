package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * A song a {@link SongMaker} made: its audio (48 kHz stereo for ACE-Step and YuE2), and the seed it was made with,
 * the one asked for or the one picked, to make it again.
 */
public record Song(Track track, long seed) {
    public Song {
        Objects.requireNonNull(track, "track");
    }
}
