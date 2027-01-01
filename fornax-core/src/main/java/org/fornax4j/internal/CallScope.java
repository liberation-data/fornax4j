package org.fornax4j.internal;

import java.security.SecureRandom;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Who a call runs for, on the thread it runs on: an opaque key of its principal, bound by the host that knows who that
 * is (Fornax4j Server, for each request), so that work keyed by principal (one principal's cached prompts kept apart
 * from another's) can read it where the call is submitted, on the caller's thread. Null where nothing is bound: a call
 * in-process, or a host that binds none, which works as it did before there were keys.
 *
 * <p>A key is the same object for the same principal for the life of the process ({@link #of}), and says nothing of
 * who it is: compare keys with {@code ==} or {@link Object#equals}, nothing else. Where a key can't go (native code, a
 * worker process), its {@link Key#token} stands for it, compared the same way. Work handed to another thread takes
 * the key with it only if it is wrapped ({@link #wrap}); deferred work binds the key it was made with when it runs.
 * The host may bind a context of its own with the key ({@link #call(Bound, Supplier)}), which goes wherever the key
 * goes and which only the host reads ({@link #context()}): the request a call is for, say.
 *
 * <p>Internal plumbing for Fornax4j's own modules, public only because they are other modules; not an API for
 * applications, and it may change in any release.
 */
public final class CallScope {
    /** A principal, opaque. */
    public static final class Key {
        private final long token;

        private Key() {
            long t;
            do { t = RANDOM.nextLong(); } while (t == NONE || !TOKENS.add(t));
            this.token = t;
        }

        /**
         * A number for this key, for where the key itself can't go (to native code, to a worker process, which compare
         * it for equality only): random, made with the key, so it says nothing of the principal or of when it was
         * first seen; never {@link #NONE}, and no other key's.
         */
        public long token() { return token; }

        @Override public String toString() { return "CallScope.Key@" + Integer.toHexString(System.identityHashCode(this)); }
    }

    /** What is bound on a thread: a principal's key, and its host's context for the call, opaque here (null for none). */
    public record Bound(Key key, Object context) {}

    /** {@link #token()}'s for no key bound. */
    public static final long NONE = 0;

    private static final SecureRandom RANDOM = new SecureRandom();
    /** Every key's token: so no two keys have one. */
    private static final Set<Long> TOKENS = ConcurrentHashMap.newKeySet();
    /** Each principal's key, made once: so a key is stable for the life of the process. */
    private static final ConcurrentHashMap<List<String>, Key> KEYS = new ConcurrentHashMap<>();
    private static final ThreadLocal<Bound> CURRENT = new ThreadLocal<>();

    private CallScope() {}

    /** The key of the principal of this kind and name (a caller's kind, say, and its name within it): always the same one. */
    public static Key of(String kind, String name) {
        return KEYS.computeIfAbsent(List.of(Objects.requireNonNull(kind, "kind"), Objects.requireNonNull(name, "name")),
                k -> new Key());
    }

    /** The key bound on this thread; null for none. */
    public static Key key() {
        Bound b = CURRENT.get();
        return b == null ? null : b.key();
    }

    /** The {@link Key#token} of the key bound on this thread; {@link #NONE} for none. */
    public static long token() {
        Key k = key();
        return k == null ? NONE : k.token;
    }

    /** The host's context bound on this thread with its key; null for none. */
    public static Object context() {
        Bound b = CURRENT.get();
        return b == null ? null : b.context();
    }

    /** What is bound on this thread, to bind on another ({@link #call(Bound, Supplier)}); null for nothing. */
    public static Bound bound() { return CURRENT.get(); }

    /** {@code work} with {@code key} bound on this thread (null for none), and what was bound before bound again after. */
    public static <T> T call(Key key, Supplier<T> work) { return call(key == null ? null : new Bound(key, null), work); }

    /** {@code work} with {@code bound} bound on this thread (null for nothing), and what was bound before bound again after. */
    public static <T> T call(Bound bound, Supplier<T> work) {
        Bound before = CURRENT.get();
        if (bound == null) CURRENT.remove();
        else CURRENT.set(bound);
        try { return work.get(); }
        finally {
            if (before == null) CURRENT.remove();
            else CURRENT.set(before);
        }
    }

    /** {@link #call(Key, Supplier)} for work that gives nothing back. */
    public static void run(Key key, Runnable work) {
        call(key, () -> {
            work.run();
            return null;
        });
    }

    /** {@link #call(Bound, Supplier)} for work that gives nothing back. */
    public static void run(Bound bound, Runnable work) {
        call(bound, () -> {
            work.run();
            return null;
        });
    }

    /** {@code work} with what is bound here now bound on whichever thread runs it. */
    public static Runnable wrap(Runnable work) {
        Objects.requireNonNull(work, "work");
        Bound bound = bound();
        return () -> run(bound, work);
    }
}
