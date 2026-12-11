package org.liberationdata.fornax.api;

import java.util.List;
import java.util.Objects;

/**
 * What a {@link Detector} found in an image: the image's size, as the model saw it (upright, for a JPEG stored turned),
 * and each thing found, as a Fornax4j Server's {@code /v1/detections} answers.
 *
 * @param width      the image's width in pixels
 * @param height     the image's height in pixels
 * @param detections each thing found: best first from a model that scores them (Grounding DINO), none when nothing
 *                   scored the threshold; in the order the model wrote them from one that doesn't (Florence-2)
 */
public record Detections(int width, int height, List<Detection> detections) {
    public Detections {
        if (width <= 0 || height <= 0)
            throw new IllegalArgumentException("an image is at least 1x1, not " + width + "x" + height);
        detections = List.copyOf(detections);
    }

    /**
     * One thing found: what it is, how sure the model is, and its box, in the image's pixels, from its left, top corner
     * ({@code x0}, {@code y0}) to its right, bottom one ({@code x1}, {@code y1}). Its label is one of those asked for, or,
     * from a model asked with none, the model's own name for it.
     *
     * <p>A score is the model's own, from 0 to 1, comparable only with the others of the same model: not a calibrated
     * probability. It is null from a model that gives none: Florence-2 writes its boxes as text, and nothing in that
     * text says how sure it is, so any number here would be made up.
     */
    public record Detection(String label, Float score, float x0, float y0, float x1, float y1) {
        public Detection {
            Objects.requireNonNull(label, "label");
            if (score != null && !Float.isFinite(score)) throw new IllegalArgumentException("a score is a number, not " + score);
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
