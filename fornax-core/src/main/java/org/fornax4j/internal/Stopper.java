package org.fornax4j.internal;

import java.util.function.Supplier;

/**
 * Stops one running generation from another thread (a client that has gone) or from its own callback (a stop
 * sequence). A stop asked for before the model is attached takes effect when it is. What it attaches is whatever stops
 * just that request: a serial model's {@code cancel()}, or, on a model with slots, the request's own subscription,
 * never the whole model.
 *
 * <p>Here, in fornax-core, because Fornax4j Server makes one per request and the engine modules' providers attach
 * their models to it ({@link JsonChat#chatJson}).
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public final class Stopper {
    private Runnable cancel;
    private boolean requested;

    /** Stops through {@code cancel} from now on: at once if a stop was already asked for. */
    public synchronized void attach(Runnable cancel) {
        this.cancel = cancel;
        if (requested) cancel.run();
    }

    /** The generation has ended: a stop asked for now cancels nothing. */
    public synchronized void detach() { cancel = null; }

    public synchronized void stop() {
        requested = true;
        if (cancel != null) cancel.run();
    }

    /** Whether a stop has been asked for, attached or not. */
    public synchronized boolean requested() { return requested; }

    /**
     * {@code work} with {@code cancel} attached while it runs, detached once it returns or throws: a serial model's
     * generation, which {@code cancel} ends with the text so far.
     */
    public <T> T during(Runnable cancel, Supplier<T> work) {
        attach(cancel);
        try { return work.get(); }
        finally { detach(); }
    }
}
