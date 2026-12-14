package org.fornax4j.onnx;

/**
 * An ONNX model Fornax won't hand to a runtime: its bytes break a rule checked before any runtime parses them, such
 * as data outside the file or an operator domain that isn't allowed.
 *
 * <p>The message is fixed words chosen by Fornax, never text taken from the model, so a hostile file can't write into
 * logs or error replies through it.
 */
public final class ModelRefused extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** What a refusal in an isolation worker is rebuilt with in the caller's JVM ({@link OnnxModel} lists it). */
    public ModelRefused(String message) {
        super(message);
    }
}
