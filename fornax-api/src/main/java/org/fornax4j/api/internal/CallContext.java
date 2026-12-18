package org.fornax4j.api.internal;

import org.fornax4j.api.Priority;
import org.fornax4j.api.UsageMeter;

import java.util.Objects;

/**
 * What a call takes from the thread that makes it to the thread that does its work: the class asked for
 * ({@link Priority#where}) and the meter set ({@link UsageMeter#where}). Each is a thread's own, so an async call takes
 * them as it is made ({@link #capture}) and does its work under them on the other thread ({@link #run}, {@link #wrap}),
 * as it would have run on the first. Each is put back after, however the work ends. A value carried the same way later
 * belongs here, so that every async call carries it.
 *
 * <p>Internal: it is public only so Fornax's own modules can carry a call's context, and may change in any release.
 */
public final class CallContext {
    /** The class asked for as it was taken, or null for none. */
    private final Priority priority;
    /** The meter set as it was taken, or null for none. */
    private final UsageMeter meter;

    private CallContext(Priority priority, UsageMeter meter) {
        this.priority = priority;
        this.meter = meter;
    }

    /** This thread's class asked for and meter, either or both none: taken as a call is made, for its work's thread. */
    public static CallContext capture() {
        return new CallContext(Priority.requested().orElse(null), Metering.current());
    }

    /**
     * Runs {@code op} on this thread at the class taken (only ever lowering this thread's, as {@link Priority#where}
     * does) and counted by the meter taken (replacing this thread's, as {@link UsageMeter#where} does), and puts both
     * back after, however it ends. A class not taken leaves this thread's as it is; a meter not taken runs it with
     * none, as {@link UsageMeter#where} does for null.
     */
    public <T, X extends Throwable> T run(Priority.Op<T, X> op) throws X {
        Objects.requireNonNull(op, "op");
        return UsageMeter.<T, X>where(meter, () -> priority == null ? op.call() : Priority.where(priority, op));
    }

    /** {@code op}, to be run on another thread by {@link #run}. */
    public Runnable wrap(Runnable op) {
        Objects.requireNonNull(op, "op");
        return () -> run(() -> {
            op.run();
            return null;
        });
    }
}
