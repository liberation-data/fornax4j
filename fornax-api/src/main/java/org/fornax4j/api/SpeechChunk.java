package org.fornax4j.api;

import java.util.Objects;

/**
 * A piece of streamed speech ({@link Speaker#speakAsync}): the speech of one piece of the text, a sentence or (for a
 * long first sentence) a clause, given as soon as it is spoken so that it can play while the rest is made. Its samples
 * are as {@link Speech}'s are: mono, from -1 to 1, 16-bit values.
 *
 * <p>Each chunk also says which piece it is, and of how many: speech's own unit of progress, as the text is cut up
 * before anything is spoken, so a caller can show how far it has got ({@link #progress}) as it shows an image's steps.
 *
 * @param samples    the piece's speech
 * @param sampleRate its rate: the model's own, or the one asked for; the same for every chunk of a call
 * @param text       the piece of the text it speaks, as the text has it but for the whitespace around it: for captions,
 *                   or to know how far a conversation got before it was cut off
 * @param piece      which piece of the text it is, from 1; 0 where that isn't known
 * @param pieces     how many pieces the text has, the same in every chunk of a call; 0 where that isn't known (a chunk
 *                   from a Fornax4j Server from before it said so)
 * @param speedMethod how the piece was made at the speed asked for ({@link SpeedMethod}), the same for every chunk of a
 *                   call; null where that isn't known (a chunk from a server from before it said, or raw audio)
 */
public record SpeechChunk(float[] samples, int sampleRate, String text, int piece, int pieces, SpeedMethod speedMethod) {
    public SpeechChunk {
        Objects.requireNonNull(samples, "samples");
        Objects.requireNonNull(text, "text");
        if (sampleRate <= 0) throw new IllegalArgumentException("sampleRate must be positive, not " + sampleRate);
        if (piece < 0) throw new IllegalArgumentException("piece must be 0 or more, not " + piece);
        if (pieces < 0) throw new IllegalArgumentException("pieces must be 0 or more, not " + pieces);
        if (pieces > 0 && (piece < 1 || piece > pieces))
            throw new IllegalArgumentException("piece must be from 1 to " + pieces + ", not " + piece);
    }

    /**
     * A chunk that doesn't say which piece it is, as chunks were made before they said so: kept so that code that
     * makes its own (a test's, a plugin's) still compiles.
     */
    public SpeechChunk(float[] samples, int sampleRate, String text) { this(samples, sampleRate, text, 0, 0, null); }

    /**
     * A chunk that doesn't say how it was made at its speed, as chunks were made before they said so: kept so that code
     * that makes its own still compiles.
     */
    public SpeechChunk(float[] samples, int sampleRate, String text, int piece, int pieces) {
        this(samples, sampleRate, text, piece, pieces, null);
    }

    /** How long it lasts. */
    public double seconds() { return samples.length / (double) sampleRate; }

    /**
     * How far the speech has got once this chunk is played, as a {@link Progress}: so that a caller that shows an
     * image's progress shows speech's the same way. Its progress is this piece's number and its
     * total the number of pieces (0, unknown, where the chunk doesn't say), with a line such as "Part 2 of 5". "Part"
     * rather than "sentence", as a long first sentence is cut at a clause. No estimate of the time left, as a chunk
     * alone has nothing to go by.
     */
    public Progress progress() {
        String message = pieces > 0 ? "Part " + piece + " of " + pieces : piece > 0 ? "Part " + piece : "Speaking";
        return new Progress(piece, pieces, message);
    }
}
