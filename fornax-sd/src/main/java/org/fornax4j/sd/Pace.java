package org.fornax4j.sd;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The pace each image model has kept in this process: seconds per sampling step per megapixel, from the steps the
 * engine timed, each new step moving it {@link #WEIGHT} of the way, so that a slower or faster spell (another job on
 * the GPU, a cold cache) shows without one odd step swinging it. {@link ImageProgress} estimates a call's time left
 * from it before the call has a pace of its own. Per process: a restart starts with none.
 */
final class Pace {
    /** How far one step's pace moves the one kept: a little, so a long run of steps decides. */
    static final double WEIGHT = 0.2;

    private final Map<String, Double> perMegapixel = new ConcurrentHashMap<>();

    /** The seconds per step per megapixel kept for {@code model}, or null before it has run a step. */
    Double of(String model) { return perMegapixel.get(model); }

    /** A step of {@code model} that took this long per megapixel; one that isn't a positive number is passed over. */
    void heard(String model, double secondsPerMegapixel) {
        if (!(secondsPerMegapixel > 0) || Double.isInfinite(secondsPerMegapixel)) return;
        perMegapixel.merge(model, secondsPerMegapixel, (kept, now) -> kept + WEIGHT * (now - kept));
    }
}
