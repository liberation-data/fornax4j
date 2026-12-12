package org.fornax4j;

/**
 * A model that can't be used any more, as the engines and {@link ModelPool} throw it, with the detail: a computation
 * in it failed part-way, when its GPU may still have been at work, so nothing else runs in it. Every later call on it
 * throws this too. Close it, which gives its memory back, and load it again to go on; {@link ModelPool} does both.
 * <p>
 * Its message is the engine's own, with what a local user needs (a pool key, which may be a path; a worker's pid; the
 * backend's words): fornax-api's providers and Fornax4j Server give their callers
 * {@link org.fornax4j.api.ModelFailedException#of} instead, which keeps this as its cause or in the log.
 * A fornax-api {@code ModelFailedException}, and so an IllegalStateException, as the engines threw for it before, so
 * that code catching either still does.
 * <p>
 * When the device itself was lost, the message says to restart the application ({@link #deviceLost()}): no model loads
 * on that device again in this process. An isolation worker, which is a process of its own, restarts itself instead: a
 * model in one fails with a message that says the device was lost in its worker, without those words, so that this
 * process goes on loading.
 */
public final class ModelFailedException extends org.fornax4j.api.ModelFailedException {
    private static final long serialVersionUID = 1L;

    /** A public (String) constructor, so that one thrown in a worker is rebuilt as itself in the caller's JVM (Frames). */
    public ModelFailedException(String message) { super(message); }
}
