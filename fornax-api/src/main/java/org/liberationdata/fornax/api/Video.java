package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * A clip a {@link VideoMaker} made: an mp4 file's bytes (H.264, and AAC when it has sound, as ffmpeg writes it, so
 * a browser plays it), what it is, and the seed it was made with, the one asked for or the one picked, to make it
 * again. An mp4 rather than frames, because that is what a Fornax4j Server sends: in-process and remote clips are the
 * same bytes. Write it to a file as it is.
 *
 * @param mp4     the file's bytes
 * @param width   the clip's width in pixels: for the distilled set's two-stage recipe twice the draft's
 *                ({@link VideoRequest#width()})
 * @param height  the clip's height in pixels
 * @param frames  how many frames it has
 * @param fps     frames a second
 * @param seconds how long it runs: frames over fps
 * @param seed    the seed it was made with
 * @param audio   whether it has sound
 */
public record Video(byte[] mp4, int width, int height, int frames, int fps, double seconds, long seed, boolean audio) {
    public Video {
        Objects.requireNonNull(mp4, "mp4");
        if (width <= 0 || height <= 0)
            throw new IllegalArgumentException("a clip is at least 1x1, not " + width + "x" + height);
        if (frames <= 0 || fps <= 0)
            throw new IllegalArgumentException("a clip has frames and a rate, not " + frames + " at " + fps + " fps");
    }
}
