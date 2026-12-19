package org.fornax4j.server;

import org.fornax4j.api.Priority;
import org.fornax4j.api.plugin.Action;
import org.fornax4j.api.plugin.Caller;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who a request or a plugin's call is for, and what its access rules have decided of it so far ({@link Access}), on
 * the threads it runs on: set around the route ({@link #where}) as its {@link Priority} is, taken by a video job with
 * its priority as it is made ({@link VideoJobs}), and read where the decision is taken ({@link AccessEngines},
 * {@link GatedProviders}). A {@code ThreadLocal} set and restored around the work, as {@link Priority#where}'s is.
 *
 * <p>A request's context decides each action once, for the rest of the request ({@link #once}); a plugin's
 * {@code onBehalfOf} decides at each call. The server's own work, with no request behind it (its saved pins at start),
 * runs in a context of the server's own ({@link #server}). Where the server has access rules, work that reaches them
 * with no context at all is refused ({@link Access#decideHere}): a thread that lost its request's context fails closed.
 *
 * <p>Each context has an id ({@link #request}), the one its actions and its record carry ({@link Action#request}): made
 * here, a random UUID, never from anything a client sent. A plugin's {@code onBehalfOf} run inside another context
 * takes that one's id, so a plugin's calls inside a request share the request's.
 */
final class CallContext {
    private static final ThreadLocal<CallContext> CURRENT = new ThreadLocal<>();

    /** Who it is for; null until identified, and for a request refused before. */
    private volatile Caller caller;
    /** When it came in, for its records. */
    private final Instant started;
    /** Whether an action is decided once for all of it (a request), or at each call ({@code onBehalfOf}). */
    private final boolean once;
    /** What was decided of each action, by its kind, model and plugin: a refusal, or {@link #ALLOWED}. */
    private final Map<String, ApiError> decided = new ConcurrentHashMap<>();
    /** Every action decided, by its kind, model and plugin, in the order first decided, as first decided. */
    private final Map<String, Action> actions = new LinkedHashMap<>();   // guarded by itself
    /** Whether its caller or its access rules refused it: its record's outcome. */
    private volatile boolean refused;
    /** Its id, for its actions and its record ({@link Action#request}). */
    private final String request;

    /** What {@link #decided} holds for an action allowed (a map holds no null). */
    static final ApiError ALLOWED = new ApiError(200, "allowed", "allowed", null, null);

    /**
     * @param caller  who it is for; null until identified
     * @param started when it came in
     * @param once    whether an action is decided once for all of it, else at each call
     * @param request its id ({@link Action#request}): {@link #newId()}, or the enclosing context's
     */
    CallContext(Caller caller, Instant started, boolean once, String request) {
        this.caller = caller;
        this.started = Objects.requireNonNull(started, "started");
        this.once = once;
        this.request = Objects.requireNonNull(request, "request");
    }

    /** A context of its own, with an id of its own ({@link #newId()}). */
    CallContext(Caller caller, Instant started, boolean once) { this(caller, started, once, newId()); }

    /** A request's: each action decided once, from now. */
    CallContext(Caller caller) { this(caller, Instant.now(), true); }

    /** A new id: a random UUID, opaque, unique among those a server run makes. */
    static String newId() { return java.util.UUID.randomUUID().toString(); }

    /** The server's own work, with no request behind it, from {@code started}: decided as {@link Access#SERVER}. */
    static CallContext server(Instant started) { return new CallContext(Access.SERVER, started, true); }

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

    Instant started() { return started; }

    /** Its id, which its actions and its record carry. */
    String request() { return request; }

    /** Every action decided in it, each once, in the order first decided: its record's. */
    List<Action> actions() {
        synchronized (actions) { return List.copyOf(actions.values()); }
    }

    boolean refused() { return refused; }

    void refuse() { refused = true; }

    /** What was decided of {@code action} in this context, or null when nothing yet, or when it decides at each call. */
    ApiError decided(Action action) { return once ? decided.get(key(action)) : null; }

    /**
     * Keeps what was decided of {@code action} ({@link #ALLOWED}, or the refusal), and the action for its record; gives
     * what is kept: deciding once, the first decision where two threads decided the same action at once, else this one.
     */
    ApiError decide(Action action, ApiError outcome) {
        String key = key(action);
        synchronized (actions) { actions.putIfAbsent(key, action); }
        if (!once) {
            if (outcome != ALLOWED) refused = true;
            return outcome;
        }
        ApiError kept = decided.putIfAbsent(key, outcome);
        if (kept == null && outcome != ALLOWED) refused = true;
        return kept == null ? outcome : kept;
    }

    private static String key(Action a) { return a.kind() + " " + a.model() + " " + a.via(); }
}
