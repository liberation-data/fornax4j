package org.fornax4j.server;

import org.fornax4j.api.Priority;
import org.fornax4j.api.plugin.Action;
import org.fornax4j.api.plugin.Caller;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who a request or a plugin's call is for, and what its access rules have decided of it so far ({@link Access}), on
 * the threads it runs on: set around the route ({@link #where}) as its {@link Priority} is, taken by a video job with
 * its priority as it is made ({@link VideoJobs}), and read where the decision is taken ({@link AccessEngines},
 * {@link GatedProviders}). A {@code ThreadLocal} set and restored around the work, as {@link Priority#where}'s is.
 *
 * <p>Work with none (the server's own: its start, its saved pins, an embedding app's {@code FornaxServer.fornax()})
 * has no request behind it, and isn't decided.
 */
final class CallContext {
    private static final ThreadLocal<CallContext> CURRENT = new ThreadLocal<>();

    /** Who it is for; null until identified, and for a request refused before. */
    private volatile Caller caller;
    /** What was decided of each action, by its kind and model: a refusal, or {@link #ALLOWED}. */
    private final Map<String, ApiError> decided = new ConcurrentHashMap<>();
    /** The first action decided, for its record; null for none. */
    private volatile Action first;
    /** Whether its caller or its access rules refused it: its record's outcome. */
    private volatile boolean refused;

    /** What {@link #decided} holds for an action allowed (a map holds no null). */
    static final ApiError ALLOWED = new ApiError(200, "allowed", "allowed", null, null);

    CallContext(Caller caller) { this.caller = caller; }

    /** The context set on this thread, or null for none. */
    static CallContext current() { return CURRENT.get(); }

    /**
     * Runs {@code op} with {@code context} set on this thread (none, for null), and at no higher a class than its
     * caller's own ({@link Caller#priority}, through {@link Priority#where}); the enclosing one's again after.
     */
    static <T, X extends Throwable> T where(CallContext context, Priority.Op<T, X> op) throws X {
        CallContext before = CURRENT.get();
        CURRENT.set(context);
        try {
            Caller c = context == null ? null : context.caller;
            return c == null || c.priority() == null ? op.call() : Priority.where(c.priority(), op);
        } finally {
            if (before == null) CURRENT.remove();
            else CURRENT.set(before);
        }
    }

    Caller caller() { return caller; }

    void identified(Caller c) { this.caller = c; }

    Action first() { return first; }

    boolean refused() { return refused; }

    void refuse() { refused = true; }

    /** What was decided of {@code action} in this context, or null when nothing yet. */
    ApiError decided(Action action) { return decided.get(key(action)); }

    /**
     * Keeps what was decided of {@code action} ({@link #ALLOWED}, or the refusal), the first decided for its record;
     * gives what is kept, which is the first decision where two threads decided the same action at once.
     */
    ApiError decide(Action action, ApiError outcome) {
        ApiError kept = decided.putIfAbsent(key(action), outcome);
        if (first == null) first = action;
        if (kept == null && outcome != ALLOWED) refused = true;
        return kept == null ? outcome : kept;
    }

    private static String key(Action a) { return a.kind() + " " + a.model(); }
}
