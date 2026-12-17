package org.fornax4j.sd;

import org.fornax4j.api.Progress;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * An image request's {@link Progress}, told as it goes: its sampling steps counted across every image it draws, one
 * engine request each, so that the total is the sum of their steps. Before the first step it is told what the call
 * waits on (its turn for the model, the load, the prompt's rewriting), at 0 of the total. A step told past an image's
 * steps (a sampler that takes a pass more) counts as its last; one below a step told already (a pass begun again) goes
 * untold: progress only rises, and its message never says less than the progress.
 *
 * <p>Each progress says about how long the steps left will take ({@link Progress#remaining}), counting a step's work as
 * its image's megapixels: from the seconds the engine timed this call's steps once it has some, and before that from
 * the model's {@link Pace} in this process (none before the model's first step). Each step timed goes into that pace.
 */
final class ImageProgress {

    private final Consumer<Progress> to;
    private final int[] steps;
    /** Each image's megapixels: a step's work. */
    private final double[] megapixels;
    private final long total;
    /** Every step's work, in step-megapixels. */
    private final double work;
    private final String model;
    private final Pace pace;
    private double told;
    /** The work done as told, and the work and seconds of the steps the engine timed in this call. */
    private double done, timedWork, timedSeconds;

    /** For the engine's requests, in the order they are drawn, telling {@code to}: with no pace to go by. */
    ImageProgress(List<DiffusionModel.Request> requests, Consumer<Progress> to) { this(requests, null, new Pace(), to); }

    /**
     * For the engine's requests, in the order they are drawn, telling {@code to}, estimating the time left from
     * {@code model}'s {@code pace} until this call has a pace of its own, and adding its steps to it.
     */
    ImageProgress(List<DiffusionModel.Request> requests, String model, Pace pace, Consumer<Progress> to) {
        this.to = Objects.requireNonNull(to, "to");
        this.model = model;
        this.pace = Objects.requireNonNull(pace, "pace");
        this.steps = requests.stream().mapToInt(DiffusionModel.Request::steps).toArray();
        this.megapixels = requests.stream().mapToDouble(r -> (double) r.width() * r.height() / 1e6).toArray();
        long sum = 0;
        double w = 0;
        for (int i = 0; i < steps.length; i++) {
            sum += steps[i];
            w += steps[i] * megapixels[i];
        }
        this.total = sum;
        this.work = w;
    }

    /** It waits its turn for the model, held by another call. */
    void waiting() { tell(0, 0, "Waiting for the model"); }

    /** It loads the model. */
    void loading() { tell(0, 0, "Loading the model"); }

    /** The model's prompt upsampler rewrites the prompt. */
    void upsampling() { tell(0, 0, "Rewriting the prompt"); }

    /** The sink for the engine's run of image {@code i}, from 0: each step it tells is counted after the images before. */
    Sd.ProgressSink image(int i) {
        Objects.checkIndex(i, steps.length);
        long before = 0;
        double workBefore = 0;
        for (int j = 0; j < i; j++) {
            before += steps[j];
            workBefore += steps[j] * megapixels[j];
        }
        long base = before;
        double baseWork = workBefore;
        return (step, of, seconds) -> {
            timed(i, seconds);
            int done = Math.clamp(step, 0, steps[i]);
            String where = "step " + done + " of " + steps[i];
            tell(base + done, baseWork + done * megapixels[i], steps.length == 1 ? "Step " + done + " of " + steps[i]
                    : "Image " + (i + 1) + " of " + steps.length + ", " + where);
        };
    }

    /** A step of image {@code i} that took {@code seconds}: this call's pace, and the model's. */
    private synchronized void timed(int i, float seconds) {
        if (!(seconds > 0) || Float.isInfinite(seconds) || !(megapixels[i] > 0)) return;
        timedSeconds += seconds;
        timedWork += megapixels[i];
        if (model != null) pace.heard(model, seconds / megapixels[i]);
    }

    /** About how long the work left will take, by this call's pace, else the model's; null with neither. */
    private Duration remaining(double workDone) {
        Double perMegapixel = timedWork > 0 ? Double.valueOf(timedSeconds / timedWork) : model == null ? null : pace.of(model);
        if (perMegapixel == null) return null;
        double seconds = Math.max(0, work - workDone) * perMegapixel;
        return Duration.ofMillis(Math.round(seconds * 1000));
    }

    private synchronized void tell(double progress, double workDone, String message) {
        if (progress < told) return;
        told = progress;
        done = Math.max(done, workDone);
        to.accept(new Progress(progress, total, message, remaining(done)));
    }
}
