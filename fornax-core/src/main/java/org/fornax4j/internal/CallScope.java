package org.fornax4j.internal;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Who a call runs for, on the thread it runs on: an opaque key of its principal, bound by the host that knows who that
 * is (Fornax4j Server, for each request), so that work keyed by principal (one principal's cached prompts kept apart
 * from another's) can read it where the call is submitted, on the caller's thread. Null where nothing is bound: a call
 * in-process, or a host that binds none, which works as it did before there were keys.
 *
 * <p>A key is the same object for the same principal for the life of the process ({@link #of}), and says nothing of
 * who it is: compare keys with {@code ==} or {@link Object#equals}, nothing else. Work handed to another thread takes
 * the key with it only if it is wrapped ({@link #wrap}); deferred work binds the key it was made with when it runs.
 *
 * <p>Internal plumbing for Fornax4j's own modules, public only because they are other modules; not an API for
 * applications, and it may change in any release.
 */
public final class CallScope {
    /** A principal, opaque. */
    public static final class Key {
        private Key() {}

        @Override public String toString() { return "CallScope.Key@" + Integer.toHexString(System.identityHashCode(this)); }
    }

    /** Each principal's key, made once: so a key is stable for the life of the process. */
    private static final ConcurrentHashMap<List<String>, Key> KEYS = new ConcurrentHashMap<>();
    private static final ThreadLocal<Key> CURRENT = new ThreadLocal<>();

    private CallScope() {}

    /** The key of the principal of this kind and name (a caller's kind, say, and its name within it): always the same one. */
    public static Key of(String kind, String name) {
        return KEYS.computeIfAbsent(List.of(Objects.requireNonNull(kind, "kind"), Objects.requireNonNull(name, "name")),
                k -> new Key());
    }

    /** The key bound on this thread; null for none. */
    public static Key key() { return CURRENT.get(); }

    /** {@code work} with {@code key} bound on this thread (null for none), and what was bound before bound again after. */
    public static <T> T call(Key key, Supplier<T> work) {
        Key before = CURRENT.get();
        CURRENT.set(key);
        try { return work.get(); }
        finally {
            if (before == null) CURRENT.remove();
            else CURRENT.set(before);
        }
    }

    /** {@link #call} for work that gives nothing back. */
    public static void run(Key key, Runnable work) {
        call(key, () -> {
            work.run();
            return null;
        });
    }

    /** {@code work} with the key bound here now bound on whichever thread runs it. */
    public static Runnable wrap(Runnable work) {
        Objects.requireNonNull(work, "work");
        Key key = key();
        return () -> run(key, work);
    }
}
