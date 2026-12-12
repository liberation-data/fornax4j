package org.fornax4j.onnx;

/** The runtime reported an error: its own code and message. */
public final class RuntimeFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int code;

    RuntimeFailure(int code, String message) {
        super(message);
        this.code = code;
    }

    /** As rebuilt in the caller's JVM from an isolation worker, which carries the message but not the code. */
    public RuntimeFailure(String message) {
        this(-1, message);
    }

    /** The runtime's error code (for ONNX Runtime, its {@code OrtErrorCode}); -1 when it crossed from a worker. */
    public int code() {
        return code;
    }
}
