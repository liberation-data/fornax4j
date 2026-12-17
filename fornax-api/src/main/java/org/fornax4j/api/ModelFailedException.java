package org.fornax4j.api;

/**
 * A model can't be used any more: a computation in it failed part-way, usually on the GPU, so nothing else runs in
 * it. Close it and load it again to go on; in-process the pool does both, and a Fornax4j Server does the same, so the
 * next call loads it anew. It isn't the request's fault, so don't send the same request again as it is in the hope of
 * another answer: it may fail the new model too.
 *
 * <p>Its message is deliberately short, and the same in-process and from a server ({@link #of}): one of two fixed
 * sentences, never a path, a worker's pid or the backend's own words, which a server's caller has no business seeing.
 * The detail is in its cause in-process, and in the server's log.
 *
 * <p>When the device itself was lost ({@link #deviceLost()}), no model loads on it again in this process (or the
 * server's): the message says to restart the application. An IllegalStateException, as the engines threw for a failed
 * model before, so that code catching that still does. Not final: fornax-core's own
 * {@code org.fornax4j.ModelFailedException}, which the engines throw, is one.
 */
public class ModelFailedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /** The words a lost device's message has (native/fornax_failed.h's RESTART, from the backend's own message). */
    static final String RESTART = "restart the application";

    /** The message when the device was lost: nothing loads on it again until the process restarts. */
    public static final String DEVICE_LOST = "the GPU device was lost: " + RESTART;

    /**
     * The message for any other failure. A pool reloads the model on the next call unless failed models have kept
     * memory that only the process's end gives back (a close that failed part-way too), when it refuses instead.
     */
    public static final String FAILED = "a computation in the model failed part-way, so it can't be used any more:"
            + " the next call loads it again, unless failed models kept memory that only a restart gives back";

    /** With this message: the remote side's, which is the server's {@link #of} message already. */
    public ModelFailedException(String message) { super(message); }

    /** With this message and cause: for {@link #of}, and for a subclass that keeps an engine's detail. */
    protected ModelFailedException(String message, Throwable cause) { super(message, cause); }

    /**
     * The failure as a caller is told it, in-process or by a server: {@link #DEVICE_LOST} if {@code cause} says the
     * device was lost, else {@link #FAILED}, with {@code cause} (the engine's, with its detail) as its cause.
     */
    public static ModelFailedException of(Throwable cause) {
        boolean lost = cause instanceof ModelFailedException m ? m.deviceLost() : deviceLost(cause.getMessage());
        return new ModelFailedException(lost ? DEVICE_LOST : FAILED, cause);
    }

    /** Whether the device was lost: no model can load on it until the process is restarted. From its own message. */
    public boolean deviceLost() { return deviceLost(getMessage()); }

    /** Whether a failure's message says the device was lost. */
    public static boolean deviceLost(String message) { return message != null && message.contains(RESTART); }
}
