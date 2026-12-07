package org.liberationdata.fornax.internal;

import java.time.Duration;

/**
 * What a server's log says of a model its bounded shutdown ({@code ModelPool.close(Duration)}) stopped waiting for.
 *
 * <p>Here, in fornax-core, because two servers stop this way: Fornax4j Server (fornax-server) and Fornax Studio's
 * server (fornax-studio-server), which don't depend on each other.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class StoppedWaiting {
    private StoppedWaiting() {}

    /**
     * {@code stopped waiting after 10 s for qwen3-4b (chat) to finish loading: leaving it to the process's end}, for
     * {@code model} as the log names it, a load under way or not, and the time waited (in milliseconds where it isn't
     * whole seconds).
     */
    public static String words(String model, boolean loading, Duration timeout) {
        String after = timeout.toMillis() % 1000 == 0 ? timeout.toSeconds() + " s" : timeout.toMillis() + " ms";
        return "stopped waiting after " + after + " for " + model + (loading ? " to finish loading" : ", still in use")
                + ": leaving it to the process's end";
    }
}
