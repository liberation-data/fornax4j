package org.liberationdata.fornax.api;

import java.util.List;
import java.util.Objects;

/**
 * What to look for in an image ({@link Detector#detect(DetectRequest)}): the image, the labels naming what to find, and
 * what a Fornax4j Server's {@code /v1/detections} takes besides. {@link #of} leaves those to the model, whose own are
 * Grounding DINO's: a score of 0.3, at most 100 detections, and boxes of one label that overlap more than 0.5 reduced
 * to the best.
 *
 * <p>The values are checked when it is sent, before anything is sent or loaded, as a server checks them, so the two
 * refuse a request alike: see {@link Detector#detect(DetectRequest)}.
 *
 * @param image         a PNG or JPEG file's bytes, at most 50 MB and 16 megapixels; a JPEG a phone stored turned (its
 *                      EXIF orientation) is looked at the way it is seen, and its boxes are in that image's pixels
 * @param labels        what to look for, each a word or a short phrase ({@code "cup"}, {@code "swimming pool"}): from 1
 *                      to 64 of them
 * @param threshold     the lowest score kept, above 0 and at most 1; or null for the model's own
 * @param maxDetections at most this many, best first: 1 or more; or null for the model's own
 * @param nmsIou        boxes of one label that overlap more than this (intersection over union) are reduced to the
 *                      best, above 0 and at most 1 (1 keeps them all); or null for the model's own
 */
public record DetectRequest(byte[] image, List<String> labels, Float threshold, Integer maxDetections, Float nmsIou) {
    public DetectRequest {
        Objects.requireNonNull(image, "image");
        labels = List.copyOf(labels);
    }

    /** The labels looked for in the image, with the model's own threshold, cap and overlap. */
    public static DetectRequest of(byte[] image, List<String> labels) {
        return new DetectRequest(image, labels, null, null, null);
    }

    public DetectRequest withThreshold(float threshold) {
        return new DetectRequest(image, labels, threshold, maxDetections, nmsIou);
    }

    public DetectRequest withMaxDetections(int maxDetections) {
        return new DetectRequest(image, labels, threshold, maxDetections, nmsIou);
    }

    public DetectRequest withNmsIou(float nmsIou) {
        return new DetectRequest(image, labels, threshold, maxDetections, nmsIou);
    }
}
