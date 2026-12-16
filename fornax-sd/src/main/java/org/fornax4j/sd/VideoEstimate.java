package org.fornax4j.sd;

import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * About how long a clip will take from here ({@link org.fornax4j.api.VideoProgress#remaining}). A stage's steps cost
 * its own: the draft is made at a smaller size than the refine, so each stage keeps a pace of its own, in seconds per
 * step per megapixel-frame of the clip (its size times its frames, whatever the stage's own size: that is the stage's
 * to know, and it is the same every clip). The clip's own timed steps in a stage give that stage's pace once it has
 * one; before, the model's {@link Pace} for the stage in this process does. After the last step the engine decodes the
 * frames and the mp4 is encoded, which takes a good part of a clip: the tail, kept per model in seconds per
 * megapixel-frame, from the last step to the mp4, and counted once the model has made a clip. Where a stage still to
 * come has no pace to go by, there is no estimate.
 */
final class VideoEstimate {

    private final int[] steps;
    private final double megapixelFrames;
    private final String model;
    private final Pace pace;
    private final LongSupplier clock;
    /** Each stage's timed seconds and steps in this clip. */
    private final double[] seconds;
    private final int[] timed;
    /** When the last step was told, in the clock's nanoseconds; 0 before one. */
    private long lastStep;

    /**
     * For a clip of {@code steps} per stage, {@code width} by {@code height} by {@code frames}, of {@code model}, going
     * by and adding to {@code pace}, its time read from {@code clock} (System::nanoTime, but in tests).
     */
    VideoEstimate(int[] steps, int width, int height, int frames, String model, Pace pace, LongSupplier clock) {
        this.steps = steps.clone();
        this.megapixelFrames = (double) width * height * frames / 1e6;
        this.model = Objects.requireNonNull(model, "model");
        this.pace = Objects.requireNonNull(pace, "pace");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.seconds = new double[steps.length];
        this.timed = new int[steps.length];
    }

    private String stageKey(int stage) { return model + "|stage " + stage; }

    private String tailKey() { return model + "|decode and encode"; }

    /** A step of {@code stage} (from 1) that took {@code took} seconds: the clip's pace in the stage, and the model's. */
    synchronized void step(int stage, float took) {
        lastStep = clock.getAsLong();
        int i = Math.clamp(stage, 1, steps.length) - 1;
        if (!(took > 0) || Float.isInfinite(took) || !(megapixelFrames > 0)) return;
        seconds[i] += took;
        timed[i]++;
        pace.heard(stageKey(i + 1), took / megapixelFrames);
    }

    /**
     * The time left after {@code step} of {@code stage} (both from 1; 0 and 1 before the first step): the steps left
     * in this stage and those to come, each at its stage's pace, and the tail, where the model has made a clip.
     */
    synchronized Duration remaining(int stage, int step) {
        double left = 0;
        int from = Math.clamp(stage, 1, steps.length);
        for (int s = from; s <= steps.length; s++) {
            int stepsLeft = s == from ? Math.max(0, steps[s - 1] - step) : steps[s - 1];
            if (stepsLeft == 0) continue;
            Double rate = rate(s);
            if (rate == null) return null;
            left += stepsLeft * rate;
        }
        Double tail = pace.of(tailKey());
        if (tail != null) left += tail * megapixelFrames;
        return seconds(left);
    }

    /** The time left once the steps are done and the frames are being decoded or encoded: the tail's, less its time so far. */
    synchronized Duration encoding() {
        Double tail = pace.of(tailKey());
        if (tail == null) return null;
        double sinceLast = lastStep == 0 ? 0 : (clock.getAsLong() - lastStep) / 1e9;
        return seconds(Math.max(0, tail * megapixelFrames - sinceLast));
    }

    /** The mp4 is made: the tail, from the last step to now, goes into the model's pace for it. */
    synchronized void done() {
        if (lastStep == 0 || !(megapixelFrames > 0)) return;
        pace.heard(tailKey(), (clock.getAsLong() - lastStep) / 1e9 / megapixelFrames);
    }

    /** Stage {@code s}'s seconds per step: this clip's own once it has timed one there, else the model's kept one. */
    private Double rate(int s) {
        if (timed[s - 1] > 0) return seconds[s - 1] / timed[s - 1];
        Double kept = pace.of(stageKey(s));
        return kept == null ? null : kept * megapixelFrames;
    }

    private static Duration seconds(double s) { return Duration.ofMillis(Math.round(s * 1000)); }
}
