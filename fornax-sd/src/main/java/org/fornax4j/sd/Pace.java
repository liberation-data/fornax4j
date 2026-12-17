package org.fornax4j.sd;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The pace each model has kept in this process, by a key of the caller's: seconds per sampling step per megapixel for
 * an image model ({@link ImageProgress}), per megapixel-frame for a video stage, or per megapixel-frame for a clip's
 * decode and encode ({@link VideoEstimate}). Each new timing moves it {@link #WEIGHT} of the way, so that a slower or
 * faster spell (another job on the GPU, a cold cache) shows without one odd step swinging it. A call's time left is
 * estimated from it before the call has a pace of its own. Per process: a restart starts with none.
 */
final class Pace {
    /** How far one step's pace moves the one kept: a little, so a long run of steps decides. */
    static final double WEIGHT = 0.2;

    private final Map<String, Double> perMegapixel = new ConcurrentHashMap<>();

    /** The pace kept for {@code model} (a model, or a model and what it times), or null before it has one. */
    Double of(String model) { return perMegapixel.get(model); }

    /** A timing for {@code model} of this many seconds per unit; one that isn't a positive number is passed over. */
    void heard(String model, double secondsPerMegapixel) {
        if (!(secondsPerMegapixel > 0) || Double.isInfinite(secondsPerMegapixel)) return;
        perMegapixel.merge(model, secondsPerMegapixel, (kept, now) -> kept + WEIGHT * (now - kept));
    }
}
