package org.fornax4j;

/** A model that may fail for good ({@link ModelFailedException}), so that {@link ModelPool} doesn't lend it again. */
public interface FailableModel extends AutoCloseable {
    /** Whether a computation in it failed part-way, so that every call on it throws {@link ModelFailedException}. From any thread. */
    boolean failed();

    /**
     * What it failed with, once {@link #failed()}: its exception's message, which says when the device was lost
     * ({@link ModelFailedException#deviceLost(String)}). Null when it hasn't failed, or doesn't say; a model in a worker
     * says nothing, as a device lost there is the worker's, which restarts itself, not this process's.
     */
    default String failure() { return null; }

    /**
     * Whether its {@link #close()} kept its memory, which then lasts until the process ends: the close's own free failed
     * part-way, as when another model lost the device. Known once it has been closed; false before, and for a model
     * whose close freed it, failed or not.
     */
    default boolean keepsMemory() { return false; }

    @Override void close();
}
