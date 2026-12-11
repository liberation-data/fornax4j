package org.liberationdata.fornax.api;

import java.util.List;

/**
 * A model that finds things in an image ({@link Capability#DETECTION}) and answers with a box for each, in the image's
 * own pixels. Two kinds: an open-vocabulary detector (Grounding DINO), given the labels to look for rather than a fixed
 * list of classes it was trained on, which scores each find; and one that names what it finds itself (Florence-2), given
 * no labels, whose finds have no score. Runs in-process through fornax-onnx, and on a Fornax4j Server at
 * {@code POST /v1/detections}. Thread-safe; one image at a time per model, so calls wait their turn.
 */
public interface Detector extends Model {

    /** {@link #detect(DetectRequest)} with no labels, for a model that names what it finds itself (Florence-2). */
    default Detections detect(byte[] image) { return detect(DetectRequest.of(image)); }

    /** {@link #detect(DetectRequest)} with the model's own threshold, cap and overlap. */
    default Detections detect(byte[] image, List<String> labels) { return detect(DetectRequest.of(image, labels)); }

    /**
     * What the model finds in the request's image: what its labels name, best first; or, with none, what the model
     * finds and names itself, in the order it wrote them.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for an image that isn't a PNG's or a JPEG's
     *         bytes (WebP isn't read), more than 50 MB or more than 16 megapixels (4096x4096); more than 64 labels,
     *         or one that is blank, longer than 256 characters or has a NUL in it; a threshold or overlap that isn't
     *         above 0 and at most 1, or a cap below 1; before the model is loaded, for what the model can't use (no
     *         labels for Grounding DINO; labels, a threshold or an overlap for Florence-2, which takes none); and, once
     *         it is loaded, for a label its tokenizer can't read as one (Grounding DINO's: one with a '.' in it, or
     *         labels longer than its text encoder reads)
     * @throws ModelFailedException if the model failed part-way: not the request's fault, so not to be sent again as it
     *         is; the same message in-process and from a server. The next call loads the model again, unless the
     *         device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with something that isn't detections (the
     *         image's size, and for each a label asked for (any, for a request with none), a score or null, and a box)
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    Detections detect(DetectRequest request);
}
