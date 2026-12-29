package org.fornax4j.internal;

import org.fornax4j.api.CallTiming;
import org.fornax4j.api.LoadReport;

import java.time.Duration;
import java.util.function.Consumer;

/**
 * Told when a call's model has to be loaded before the call can run, and when it is ready: what fornax-api's streamed
 * chat gives its caller as {@code LOADING} and {@code LOADED} deltas, in-process and, through Fornax4j Server's stream
 * comments, remotely. {@code InProcessProvider} tells it only when the call itself loads the model: not for a model
 * loaded already, nor for one another call is loading, which the call waits for as it waits for a free slot (and is
 * told so, {@link #waiting}).
 *
 * <p>Here, in fornax-core, because the server and the engine modules' providers both pass it ({@link JsonChat#chatJson}).
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because they are several modules.
 * Don't build on it: it may change or go in any release.
 */
public interface LoadListener {

    /** Nothing to tell: a call whose caller doesn't stream. */
    LoadListener NONE = of(() -> {}, took -> {});

    /**
     * The model is in use to the full by other calls (or others are in line for it first), and this one waits its turn
     * for it, before it is loaded or run: at most once a call, on the call's thread, and not for a model free when asked.
     * Nothing by default: a caller whose user sees no queue has nothing to say.
     */
    default void waiting() {}

    /** The model isn't loaded, and loading it begins now. On the thread that loads it, which the call waits on. */
    void loading();

    /**
     * {@link #loading()}, with what the pool unloaded to make room for the load and about how long it will take
     * ({@link LoadReport}): what {@code InProcessProvider} tells, once room is made and before its loader runs, on the
     * thread that loads it. By default, {@link #loading()}: a listener with nothing to say of the report tells the load
     * as ever. One that says it overrides this and {@link #reports}, and is then told {@link #loading()} only by a
     * caller with no report.
     */
    default void loading(LoadReport report) { loading(); }

    /**
     * Whether this says a load's report ({@link #loading(LoadReport)}), so that one is made for it: a report asks
     * whoever decides what its caller may know of about each model the load unloaded (a server's access policy), which
     * isn't asked for a report no one hears. False by default: a listener that overrides
     * {@link #loading(LoadReport)} to say it returns true.
     */
    default boolean reports() { return false; }

    /** The model has loaded, in {@code took}, and the call runs on it next. */
    void loaded(Duration took);

    /**
     * Where the call's time went, once its work has returned: told once, on the call's thread, and not for a call that
     * failed. Nothing by default.
     */
    default void timed(CallTiming timing) {}

    /**
     * Keeps what it is told by {@link #timed}, and nothing else: for a call that streams nothing but stamps its answer
     * with where its time went, once the call has returned ({@link #get}).
     */
    final class Timing implements LoadListener {
        private volatile CallTiming timing;

        @Override public void loading() {}

        @Override public void loaded(Duration took) {}

        @Override public void timed(CallTiming timing) { this.timing = timing; }

        /** Where the call's time went; null until it has returned, and for a call that failed. */
        public CallTiming get() { return timing; }
    }

    /**
     * Tells {@code loads} everything as it is: a listener that adds to one of its methods overrides that one alone and
     * calls {@code super}, so that a method added here is forwarded by them all. A load is told as
     * {@link #loading(LoadReport)} where there is a report, which this forwards as it is: one that adds to the load's
     * start overrides that one.
     */
    class Forwarding implements LoadListener {
        private final LoadListener loads;

        public Forwarding(LoadListener loads) { this.loads = loads; }

        @Override public void waiting() { loads.waiting(); }

        @Override public void loading() { loads.loading(); }

        @Override public void loading(LoadReport report) { loads.loading(report); }

        @Override public boolean reports() { return loads.reports(); }

        @Override public void loaded(Duration took) { loads.loaded(took); }

        @Override public void timed(CallTiming timing) { loads.timed(timing); }
    }

    /** {@code loads}, told everything as it is, and {@code timed} told the call's timing too. */
    static LoadListener also(LoadListener loads, Consumer<CallTiming> timed) {
        return new Forwarding(loads) {
            @Override public void timed(CallTiming timing) {
                timed.accept(timing);
                super.timed(timing);
            }
        };
    }

    /**
     * {@link #of}, the load's report given to {@code loading}: for a caller that says it (a stream's {@code LOADING},
     * {@link org.fornax4j.api.ChatDelta#loading(LoadReport)}). {@code loading} is given null when told the load without
     * a report.
     */
    static LoadListener reporting(Consumer<LoadReport> loading, Consumer<Duration> loaded) {
        return new LoadListener() {
            @Override public void loading() { loading.accept(null); }

            @Override public void loading(LoadReport report) { loading.accept(report); }

            @Override public boolean reports() { return true; }

            @Override public void loaded(Duration took) { loaded.accept(took); }
        };
    }

    /** One of the two methods' lambdas: what a caller has, as a stream's two callbacks. */
    static LoadListener of(Runnable loading, Consumer<Duration> loaded) {
        return new LoadListener() {
            @Override public void loading() { loading.run(); }

            @Override public void loaded(Duration took) { loaded.accept(took); }
        };
    }
}
