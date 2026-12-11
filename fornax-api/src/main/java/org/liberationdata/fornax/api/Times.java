package org.liberationdata.fornax.api;

/**
 * The checks on a time in seconds that a transcription's words and a live transcription's events share, so the two
 * refuse a time with the same words.
 */
final class Times {
    private Times() {}

    /**
     * @throws IllegalArgumentException for a time that is negative or not finite
     */
    static void at(double at, String name) {
        if (!(at >= 0) || !Double.isFinite(at))
            throw new IllegalArgumentException(name + " must be a finite time from 0, not " + at);
    }

    /**
     * @throws IllegalArgumentException for a time that is negative or not finite, or an end before the start
     */
    static void span(double start, double end) {
        at(start, "start");
        if (!(end >= start) || !Double.isFinite(end))
            throw new IllegalArgumentException("end must be a finite time from the start, " + start + ", not " + end);
    }
}
