package org.fornax4j.onnx;

/**
 * A session refuses calls after a failure that may have left the runtime's state unknown: an error
 * from the execution provider or the engine, a runtime exception, a device reset. Close it and open the model again.
 * A failure that only says the call's own input was wrong doesn't break a session.
 *
 * <p>The run that breaks the session throws this too, its cause the runtime's {@link RuntimeFailure}: a caller, or
 * an isolation worker's caller, knows from that run to replace the session.
 */
public final class SessionBroken extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /** What one from an isolation worker is rebuilt with in the caller's JVM ({@link OnnxModel} lists it). */
    public SessionBroken(String message) {
        super(message);
    }

    /** The run that broke the session: {@code cause} is the runtime's failure. */
    SessionBroken(String message, RuntimeFailure cause) {
        super(message, cause);
    }
}
