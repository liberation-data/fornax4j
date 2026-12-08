package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * How far a clip has got ({@link VideoMaker#videoAsync}): what it is doing, its place in the line while it waits its
 * turn for the model, the sampling step it finished, and how much of the whole that is. A clip takes minutes, most of
 * them in the steps.
 *
 * @param phase         what it is doing
 * @param queuePosition while {@link Phase#QUEUED}, its place in the line for the model, from 1 (next), or -1 where that
 *                      isn't known (in-process it isn't: a clip there is told it waits, not behind how many); 0 once it
 *                      runs, in every other phase
 * @param step          the step finished in this stage, from 1; 0 before the first
 * @param steps         the steps this stage takes; 0 while queued or loading
 * @param stage         the stage, from 1: the distilled set's two-stage recipe drafts (stage 1) then refines (stage 2),
 *                      and each counts its steps from 1 again
 * @param stages        how many stages the recipe has: 2 for the distilled set, 1 for dev
 * @param fraction      how much of every stage's steps is done, from 0 to 1: 0 while queued or loading, 1 while
 *                      encoding
 */
public record VideoProgress(Phase phase, int queuePosition, int step, int steps, int stage, int stages, double fraction) {
    /** What a clip is doing. */
    public enum Phase {
        /** Waiting its turn: the model is making another clip, one at a time. */
        QUEUED,
        /** Loading the model, before its first step: once, until it is unloaded. */
        LOADING,
        /** Sampling: a step at a time. */
        GENERATING,
        /** Making the mp4 of the frames (and sound) with ffmpeg. */
        ENCODING
    }

    public VideoProgress {
        Objects.requireNonNull(phase, "phase");
    }
}
