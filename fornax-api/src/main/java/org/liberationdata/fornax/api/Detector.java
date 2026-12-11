package org.liberationdata.fornax.api;

import java.util.List;

/**
 * A model that finds the things a text names in an image ({@link Capability#DETECTION}): an open-vocabulary object
 * detector (Grounding DINO), given the labels to look for rather than a fixed list of classes it was trained on, which
 * answers with a box for each thing it finds, in the image's own pixels. Runs in-process through fornax-onnx; a
 * Fornax4j Server's route for it, {@code POST /v1/detections}, comes with #751. Thread-safe; one image at a time per
 * model, so calls wait their turn.
 */
public interface Detector extends Model {

    /** {@link #detect(DetectRequest)} with the model's own threshold, cap and overlap. */
    default Detections detect(byte[] image, List<String> labels) { return detect(DetectRequest.of(image, labels)); }

    /**
     * What the request's labels name in its image, best first.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for an image that isn't a PNG's or a JPEG's
     *         bytes (WebP isn't read), more than 50 MB or more than 16 megapixels (4096x4096); no labels, more than
     *         64, or one that is blank, longer than 256 characters or has a NUL in it; a threshold or overlap that isn't
     *         above 0 and at most 1, or a cap below 1; and, once the model is loaded, for a label its tokenizer can't
     *         read as one (Grounding DINO's: one with a '.' in it, or labels longer than its text encoder reads)
     * @throws ModelFailedException if the model failed part-way: not the request's fault, so not to be sent again as it
     *         is; the same message in-process and from a server. The next call loads the model again, unless the
     *         device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with something that isn't detections (the
     *         image's size, and a label asked for, a score and a box for each)
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Detections detect(DetectRequest request);
}
