package org.liberationdata.fornax;

import java.util.ArrayList;
import java.util.List;

/**
 * When speech starts and ends in a live transcription, and when its speaker is done, from a voice detector's
 * probability for each frame ({@link SpeechProbabilities}): a state machine, given one frame at a time, that counts in
 * samples at 16 kHz and never looks at the clock, so the same audio gives the same changes however fast it comes.
 *
 * <p>The thresholds are Silero's own, with a gap between them so a voice that wavers near one doesn't flap: speech
 * starts at {@link #ON} and goes on until the probability falls below {@link #OFF}. A start takes {@link #START_FRAMES}
 * frames in a row (64 ms), so a click isn't speech; an end takes {@link #END_MS} below, so a stop between words
 * isn't one. The speaker is done ({@link Kind#ENDPOINT}) once the silence since the end lasts the endpointing time.
 */
final class Endpointing {
    /** A frame at or above this is speech, while there is none. */
    static final float ON = 0.5f;
    /** A frame below this is silence, while there is speech. */
    static final float OFF = 0.35f;
    /** The frames in a row at or above {@link #ON} that start speech. */
    static final int START_FRAMES = 2;
    /** How long below {@link #OFF} ends speech. */
    static final int END_MS = 100;

    /** What changed, and the sample (at 16 kHz, from the stream's start) where it did. */
    enum Kind { STARTED, ENDED, ENDPOINT }

    /**
     * A change: for a start or an end, {@code at} is the first frame of it (the first loud frame, the first quiet
     * one); for an endpoint, the end of the frame on which the silence reached the endpointing time.
     */
    record Change(Kind kind, long at) {}

    private final int frameSamples;
    private final int endFrames;
    /** The silence, in samples, that ends a turn; 0 for none. */
    private final long endpointSamples;

    /** Frames done, and the sample where the run in progress began (loud frames before speech, quiet ones in it). */
    private long frames, runStart;
    private int run;
    private boolean speech;
    /** Where the silence after the last speech began, while no endpoint has been reached for it; -1 otherwise. */
    private long silenceFrom = -1;

    /**
     * @param frameSamples  the detector's frame, at 16 kHz
     * @param endpointingMs the silence that ends a turn, or null for none
     */
    Endpointing(int frameSamples, Integer endpointingMs) {
        if (frameSamples <= 0) throw new IllegalArgumentException("frameSamples must be positive, not " + frameSamples);
        this.frameSamples = frameSamples;
        this.endFrames = (int) Math.ceil(END_MS * 16.0 / frameSamples);
        this.endpointSamples = endpointingMs == null ? 0 : endpointingMs * 16L;
    }

    /** Whether it is in speech now. */
    boolean speech() { return speech; }

    /** The changes the next frame, with this probability, makes: none, mostly. */
    List<Change> frame(float probability) {
        long start = frames * frameSamples, end = start + frameSamples;
        frames++;
        List<Change> out = new ArrayList<>(1);
        if (!speech) {
            if (probability >= ON) {
                if (run++ == 0) runStart = start;
                if (run >= START_FRAMES) {
                    speech = true;
                    run = 0;
                    silenceFrom = -1;
                    out.add(new Change(Kind.STARTED, runStart));
                }
            } else {
                run = 0;
            }
        } else if (probability < OFF) {
            if (run++ == 0) runStart = start;
            if (run >= endFrames) {
                speech = false;
                run = 0;
                silenceFrom = runStart;
                out.add(new Change(Kind.ENDED, runStart));
            }
        } else {
            run = 0;
        }
        if (!speech && silenceFrom >= 0 && endpointSamples > 0 && end - silenceFrom >= endpointSamples) {
            silenceFrom = -1;
            out.add(new Change(Kind.ENDPOINT, end));
        }
        return out;
    }
}
