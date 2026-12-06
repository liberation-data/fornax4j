package org.liberationdata.fornax.internal;

import java.util.function.DoubleSupplier;

/**
 * Told, as {@code LocalRuntime.warm} loads the models it was given, which it loads next: for a progress bar over a
 * server's startup ({@code fornax server --progress-file}).
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
@FunctionalInterface
public interface WarmListener {

    /** Nothing to tell. */
    WarmListener NONE = (model, index, count, fraction) -> {};

    /**
     * {@code model}, the {@code index}th (from 0) of {@code count}, loads now, on the calling thread. {@code fraction}
     * says, from any thread and until the next call, how far its load has got, from 0 to 1, or NaN where its engine
     * doesn't say.
     */
    void loading(String model, int index, int count, DoubleSupplier fraction);
}
