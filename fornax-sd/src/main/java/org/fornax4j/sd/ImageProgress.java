package org.fornax4j.sd;

import org.fornax4j.api.Progress;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * An image request's {@link Progress}, told as it goes: its sampling steps counted across every image it draws, one
 * engine request each, so that the total is the sum of their steps. Before the first step it is told what the call
 * waits on (its turn for the model, the load, the prompt's rewriting), at 0 of the total. A step told past an image's
 * steps (a sampler that takes a pass more) counts as its last; one below a step told already (a pass begun again) goes
 * untold: progress only rises, and its message never says less than the progress.
 */
final class ImageProgress {

    private final Consumer<Progress> to;
    private final int[] steps;
    private final long total;
    private double told;

    /** For the engine's requests, in the order they are drawn, telling {@code to}. */
    ImageProgress(List<DiffusionModel.Request> requests, Consumer<Progress> to) {
        this.to = Objects.requireNonNull(to, "to");
        this.steps = requests.stream().mapToInt(DiffusionModel.Request::steps).toArray();
        long sum = 0;
        for (int s : steps) sum += s;
        this.total = sum;
    }

    /** It waits its turn for the model, held by another call. */
    void waiting() { tell(0, "Waiting for the model"); }

    /** It loads the model. */
    void loading() { tell(0, "Loading the model"); }

    /** The model's prompt upsampler rewrites the prompt. */
    void upsampling() { tell(0, "Rewriting the prompt"); }

    /** The sink for the engine's run of image {@code i}, from 0: each step it tells is counted after the images before. */
    Sd.ProgressSink image(int i) {
        Objects.checkIndex(i, steps.length);
        long before = 0;
        for (int j = 0; j < i; j++) before += steps[j];
        long base = before;
        return (step, of, seconds) -> {
            int done = Math.clamp(step, 0, steps[i]);
            String where = "step " + done + " of " + steps[i];
            tell(base + done, steps.length == 1 ? "Step " + done + " of " + steps[i]
                    : "Image " + (i + 1) + " of " + steps.length + ", " + where);
        };
    }

    private synchronized void tell(double progress, String message) {
        if (progress < told) return;
        told = progress;
        to.accept(new Progress(progress, total, message));
    }
}
