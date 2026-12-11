package org.liberationdata.fornax.api;

import java.util.List;
import java.util.Objects;

/**
 * What a {@link Detector} found in an image: the image's size, as the model saw it (upright, for a JPEG stored turned),
 * and each thing found, best first, as a Fornax4j Server's {@code /v1/detections} answers.
 *
 * @param width      the image's width in pixels
 * @param height     the image's height in pixels
 * @param detections each thing found, best first; none when nothing scored the threshold
 */
public record Detections(int width, int height, List<Detection> detections) {
    public Detections {
        if (width <= 0 || height <= 0)
            throw new IllegalArgumentException("an image is at least 1x1, not " + width + "x" + height);
        detections = List.copyOf(detections);
    }

    /**
     * One thing found: which of the labels asked for it is, how sure the model is, and its box, in the image's pixels,
     * from its left, top corner ({@code x0}, {@code y0}) to its right, bottom one ({@code x1}, {@code y1}). A score is the
     * model's own, from 0 to 1, comparable only with the others of the same model: not a calibrated probability.
     */
    public record Detection(String label, float score, float x0, float y0, float x1, float y1) {
        public Detection {
            Objects.requireNonNull(label, "label");
            if (!Float.isFinite(score)) throw new IllegalArgumentException("a score is a number, not " + score);
            // false of NaN, and of an infinite corner
            if (!(Float.isFinite(x0) && Float.isFinite(y0) && Float.isFinite(x1) && Float.isFinite(y1) && x0 <= x1 && y0 <= y1))
                throw new IllegalArgumentException("a box's corners are the wrong way round, or aren't numbers: ("
                        + x0 + ", " + y0 + ") to (" + x1 + ", " + y1 + ")");
        }

        /** Its box's width in pixels. */
        public float width() { return x1 - x0; }

        /** Its box's height in pixels. */
        public float height() { return y1 - y0; }
    }
}
