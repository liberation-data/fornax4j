package org.liberationdata.fornax.sd;

import org.liberationdata.fornax.ModelFailedException;

/**
 * One model's side of the shim's circuit breaker (fornax-sd/native/fornax_sd.h, native/fornax_failed.h): what a
 * {@link DiffusionModel} or an {@link Upscaler} knows, as a {@link org.liberationdata.fornax.FailableModel}, once a
 * computation in it failed part-way. The shim refuses every later call itself, with {@link Sd#FORNAX_SD_DEAD}; this keeps
 * its message, so that a pool sees the model {@link #failed()} without calling it, and whether its close kept its memory.
 */
final class Breaker {
    /** The shim's message for the run that failed, or for a close that kept the memory; null while neither happened. */
    private volatile String failure;
    private volatile boolean kept;

    boolean failed() { return failure != null; }

    String failure() { return failure; }

    boolean kept() { return kept; }

    /**
     * A run's status: {@link Sd#FORNAX_SD_DEAD} throws a {@link ModelFailedException} with the shim's message (a lost
     * device's says to restart the application), and is remembered. Anything else is the caller's to check.
     */
    void run(int status, String what) {
        if (status != Sd.FORNAX_SD_DEAD) return;
        String why = Sd.shimError();
        if (failure == null) failure = why;
        throw new ModelFailedException(what + " failed: " + why);
    }

    /**
     * A close's status: {@link Sd#FORNAX_SD_DEAD} when its free failed part-way, so what it held is kept until the
     * process ends, and the model has failed as a run's would have.
     */
    void closed(int status) {
        if (status != Sd.FORNAX_SD_DEAD) return;
        if (failure == null) failure = Sd.shimError();
        kept = true;
    }
}
