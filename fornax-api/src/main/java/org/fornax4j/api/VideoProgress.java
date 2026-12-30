package org.fornax4j.api;

import java.time.Duration;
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
 * @param remaining     about how long the clip will take from here, or null where there is nothing to go by: each
 *                      stage's steps left at the clip's own pace in that stage once it has timed one, else at the pace
 *                      the model kept in that stage in its earlier clips in this process; with the decode and the mp4's
 *                      encoding at the pace they kept in the model's earlier clips, once it has made one. The time to
 *                      wait for the model or load it isn't counted. An estimate, not a promise: it can go up as well as
 *                      down
 * @param loadReport    while {@link Phase#LOADING}, what the clip's load unloaded to make room and about how long it
 *                      will take ({@link LoadReport}), where the load has begun and says; null otherwise, and from a
 *                      server from before it
 */
public record VideoProgress(Phase phase, int queuePosition, int step, int steps, int stage, int stages, double fraction,
                            Duration remaining, LoadReport loadReport) {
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

    /** @throws IllegalArgumentException for a negative time left, or a load report in a phase other than LOADING */
    public VideoProgress {
        Objects.requireNonNull(phase, "phase");
        if (remaining != null && remaining.isNegative())
            throw new IllegalArgumentException("remaining must be 0 or more, not " + remaining);
        if (loadReport != null && phase != Phase.LOADING)
            throw new IllegalArgumentException("only LOADING has a load report, not " + phase);
    }

    /** With no load report: as before {@link #loadReport} was added. */
    public VideoProgress(Phase phase, int queuePosition, int step, int steps, int stage, int stages, double fraction,
                         Duration remaining) {
        this(phase, queuePosition, step, steps, stage, stages, fraction, remaining, null);
    }

    /** With no estimate of the time left: as before {@link #remaining} was added. */
    public VideoProgress(Phase phase, int queuePosition, int step, int steps, int stage, int stages, double fraction) {
        this(phase, queuePosition, step, steps, stage, stages, fraction, null);
    }
}
