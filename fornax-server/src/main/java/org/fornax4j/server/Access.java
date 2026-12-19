package org.fornax4j.server;

import org.fornax4j.api.plugin.AccessPolicy;
import org.fornax4j.api.plugin.Action;
import org.fornax4j.api.plugin.AllowedModels;
import org.fornax4j.api.plugin.Caller;
import org.fornax4j.api.plugin.Decision;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.plugin.Identifier;
import org.fornax4j.api.plugin.RequestHead;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.api.plugin.UsageRecorder;
import org.fornax4j.hub.ModelReferences;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The server's four extension points for an organisation's own access rules and records, each a plugin's where the
 * server's settings name one for it ({@link Settings}), else the server's default, which keeps its behaviour as it was:
 * <ul>
 *   <li>who is asking ({@link Identifier}): by default the API key the request carries, as {@link Guard} checks it,
 *       named as the keys file names it ({@link #byKey})</li>
 *   <li>whether they may ({@link AccessPolicy}): by default, yes</li>
 *   <li>what was done ({@link UsageRecorder}): by default, nothing is recorded</li>
 *   <li>which models may run: by default, any; with an allowed-models file ({@link AllowedModelsFile}) or a plugin's
 *       list ({@link AllowedModels}), those on it alone, whatever the policy says</li>
 * </ul>
 *
 * <p>A supplier named in the settings that no plugin of the server has, or that its plugin doesn't supply, stops the
 * server from starting, naming it ({@link #of}): a missing jar never means no rules. Every call to a supplier is
 * bounded by {@link Settings#timeout}, on a thread of its own with its plugin's class loader, and fails closed: a
 * caller that can't be identified, or an action that can't be decided, is refused with a generic message.
 *
 * <p>Where it is asked: a request's caller once its Host and Origin are checked, before its body is read
 * ({@link FornaxServer}); its actions after the model's name is resolved and before anything loads or downloads, once
 * per request ({@link AccessEngines}, and {@link GatedProviders} for the plugins' calls); its record as it is answered.
 */
final class Access implements AutoCloseable {
    /** How long a supplier may take to answer, unless the settings say. */
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);
    /** The caller of a request to a server with no keys. */
    static final String OPEN = "(open)";
    /** The most records waiting to be written off the requests' threads: past it, a record is dropped and logged. */
    static final int RECORD_QUEUE = 10_000;

    /** The plugins the server's settings name for each point, by name; null for the default. */
    record Names(String caller, String decision, String record, String allowedModels) {
        static final Names NONE = new Names(null, null, null, null);

        /**
         * These names with {@code other}'s where these have none.
         *
         * @throws IllegalArgumentException for a point the two name different plugins for
         */
        Names with(Names other) {
            return new Names(one("caller", caller, other.caller), one("decision", decision, other.decision),
                    one("record", record, other.record), one("allowed-models", allowedModels, other.allowedModels));
        }

        private static String one(String point, String a, String b) {
            if (a != null && b != null && !a.equals(b))
                throw new IllegalArgumentException("the server's settings name two plugins for " + point + ": " + a
                        + " and " + b + " (the builder's and the plugins file's); name one");
            return a != null ? a : b;
        }

        boolean any() { return caller != null || decision != null || record != null || allowedModels != null; }
    }

    /**
     * The server's settings for its extension points.
     *
     * @param names             the plugin named for each point
     * @param allowedModelsFile the allowed-models file, or null for none
     * @param timeout           how long a supplier may take to answer
     * @param recordWait        whether each request waits for its record, and requests are refused while records
     *                          can't be written
     */
    record Settings(Names names, java.nio.file.Path allowedModelsFile, Duration timeout, boolean recordWait) {
        static final Settings NONE = new Settings(Names.NONE, null, DEFAULT_TIMEOUT, false);

        Settings {
            Objects.requireNonNull(names, "names");
            Objects.requireNonNull(timeout, "timeout");
            if (timeout.isNegative() || timeout.isZero())
                throw new IllegalArgumentException("the extension points' time limit must be above 0, not " + timeout);
        }
    }

    /** A plugin's supplier for a point: its plugin's name and class loader, which it is called with. */
    private record Supplied<T>(String plugin, T supplier, ClassLoader loader) {}

    /** No extension points: the server as it was. */
    static final Access NONE = new Access(null, null, null, null, null, Settings.NONE, s -> {});

    private final Supplied<Identifier> identifier;
    private final Supplied<AccessPolicy> policy;
    private final Supplied<UsageRecorder> recorder;
    private final Supplied<AllowedModels> list;
    private final AllowedModelsFile file;
    private final Duration timeout;
    private final boolean recordWait;
    private final Consumer<String> log;
    /** Where the suppliers are called, each bounded; null with none. */
    private final ExecutorService calls;
    /** Where records are written off the requests' threads, one at a time, in order; null when not. */
    private final ThreadPoolExecutor records;
    /** Whether the last record written failed: logged once a run of them, and, waiting, refusing requests. */
    private final AtomicBoolean recordsFailing = new AtomicBoolean();
    /** Whether a record has been dropped for a full queue since the last written: logged once a run of them. */
    private final AtomicBoolean recordsDropped = new AtomicBoolean();

    private Access(Supplied<Identifier> identifier, Supplied<AccessPolicy> policy, Supplied<UsageRecorder> recorder,
                   Supplied<AllowedModels> list, AllowedModelsFile file, Settings settings, Consumer<String> log) {
        this.identifier = identifier;
        this.policy = policy;
        this.recorder = recorder;
        this.list = list;
        this.file = file;
        this.timeout = settings.timeout();
        this.recordWait = settings.recordWait();
        this.log = log;
        boolean any = identifier != null || policy != null || recorder != null || list != null;
        this.calls = any ? Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("fornax-access-", 0).factory()) : null;
        this.records = recorder != null && !recordWait ? new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(RECORD_QUEUE), r -> {
                    Thread t = new Thread(r, "fornax-access-records");
                    t.setDaemon(true);
                    return t;
                }) : null;
    }

    /**
     * The extension points the settings name, from {@code plugins}, and the allowed-models file, read.
     *
     * @throws IllegalArgumentException naming the plugin and the point, for a plugin named that the server hasn't, one
     *                                  that throws as it is asked for its supplier, or one that supplies none; and as
     *                                  {@link AllowedModelsFile} refuses its file
     */
    static Access of(Settings s, java.util.List<Plugins.Loaded> plugins, Consumer<String> log,
                     java.util.function.LongSupplier nanos) {
        Names n = s.names();
        if (n.allowedModels() != null && s.allowedModelsFile() != null)
            throw new IllegalArgumentException("the server has an allowed-models file (" + s.allowedModelsFile()
                    + ") and names plugin " + n.allowedModels() + " for its allowed-models list: give it one or the other");
        if (!n.any() && s.allowedModelsFile() == null) return NONE;
        var id = supplied(plugins, n.caller(), "caller", "identifier", ServerPlugin::identifier);
        var policy = supplied(plugins, n.decision(), "decision", "accessPolicy", ServerPlugin::accessPolicy);
        var recorder = supplied(plugins, n.record(), "record", "usageRecorder", ServerPlugin::usageRecorder);
        var list = supplied(plugins, n.allowedModels(), "allowed-models", "allowedModels", ServerPlugin::allowedModels);
        AllowedModelsFile file = s.allowedModelsFile() == null ? null : new AllowedModelsFile(s.allowedModelsFile(), log, nanos);
        for (var named : java.util.List.of(Optional.ofNullable(id), Optional.ofNullable(policy),
                Optional.ofNullable(recorder), Optional.ofNullable(list)))
            named.ifPresent(x -> log.accept("plugin " + x.plugin() + " supplies the server's "
                    + (x == id ? "caller" : x == policy ? "decision" : x == recorder ? "record" : "allowed-models")));
        return new Access(id, policy, recorder, list, file, s, log);
    }

    /** {@code name}'s supplier for {@code point}, by {@code get} ({@code method}); null for no name. */
    private static <T> Supplied<T> supplied(java.util.List<Plugins.Loaded> plugins, String name, String point,
                                            String method, Function<ServerPlugin, Optional<T>> get) {
        if (name == null) return null;
        Plugins.Loaded l = plugins.stream().filter(p -> p.name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("the server's settings name plugin " + name + " for its "
                        + point + ", and none of its plugins is named " + name + ": it doesn't start without it"));
        Optional<T> given;
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(l.loader);
        try { given = get.apply(l.plugin); }
        catch (RuntimeException | LinkageError e) {
            throw new IllegalArgumentException("plugin " + name + " failed giving the server's " + point + " ("
                    + method + "()): " + HostedPlugin.Log.oneLine(e.toString()), e);
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
        if (given == null || given.isEmpty())
            throw new IllegalArgumentException("the server's settings name plugin " + name + " for its " + point
                    + ", which it doesn't supply (its " + method + "() is empty)");
        return new Supplied<>(name, given.get(), l.loader);
    }

    /** Whether any point is a plugin's or the allowed-models file's: else the server is as it was. */
    boolean active() { return this != NONE; }

    /** Whether a plugin identifies callers, in place of the API keys. */
    boolean identifies() { return identifier != null; }

    /** Whether actions are decided, or recorded: what {@link AccessEngines} and {@link GatedProviders} are for. */
    boolean gates() { return policy != null || list != null || file != null || recorder != null; }

    /** The caller a request carrying the key named {@code key} (null for none) is, by default. */
    static Caller byKey(String key) { return new Caller(key == null ? OPEN : key); }

    /** The caller of the calls a plugin makes on its own, with no request behind them. */
    static Caller plugin(String name) { return new Caller("(plugin " + name + ")", null, Map.of("plugin", name)); }

    // ---- caller ----

    /**
     * Who sent the request, by the plugin that identifies callers.
     *
     * @throws ApiError a 401 when it knows no one, a 503 when it throws or doesn't answer in time; each generic
     */
    Caller identify(RequestHead head) {
        Caller c;
        try { c = call(identifier, () -> identifier.supplier().identify(head)); }
        catch (Exception e) {
            failed(identifier, "identifying a caller", e);
            throw unavailable("the server couldn't identify the request's caller just now");
        }
        if (c == null) throw unidentified();
        return c;
    }

    /** A 401: the identifier knew no one. */
    static ApiError unidentified() {
        return new ApiError(401, "invalid_request_error", "the request's caller isn't one this server knows", null,
                "unauthorized");
    }

    // ---- decision ----

    /**
     * Decides {@code kind} on the model {@code id} for {@code context}'s caller, once in the context: the allowed-models
     * list first, then the policy. {@code sha256} gives the model file's SHA-256, or null; asked at most once, and only
     * where it is read: with a policy or a recorder, which may read it from the action, or where the allowed-models list
     * doesn't have the id and has a SHA-256 on it. So a list of ids alone never has a model's file hashed.
     *
     * @throws ApiError a 403 for a refusal, with the policy's reason or the list's; a 503 where a supplier failed, didn't
     *                  answer in time, or gave null, or the allowed-models file isn't good, and while a server that
     *                  waits for its records can't write them ({@link #refusingForRecords})
     */
    void decide(CallContext context, String kind, String id, Supplier<String> sha256) {
        Action probe = new Action(kind, id, null);
        ApiError kept = context.decided(probe);
        if (kept == null) {
            Decided d = decideNow(context.caller(), kind, id, sha256);
            kept = context.decide(d.action(), d.outcome());
        }
        if (kept != CallContext.ALLOWED) throw kept;
    }

    /**
     * {@link #decide(CallContext, String, String, Supplier)} on the model {@code model} names: by its id as
     * {@code engines} resolve it ({@link Engines#canonical}), a path on disk by its real path ({@link #id}), and its
     * file's SHA-256 as {@code engines} read it ({@link Engines#digest}) from the name as resolved, so that a file in
     * the Hugging Face cache is still known by its blob's name. What both gates ask, the routes' ({@link AccessEngines})
     * and the plugins' ({@link GatedProviders}).
     */
    void decide(CallContext context, String kind, Engines engines, String model) {
        String resolved = engines.canonical(model);
        decide(context, kind, id(resolved), () -> engines.digest(resolved));
    }

    /**
     * The id a model is decided by: {@code resolved} as it is, but for a path on disk, its real path (links followed,
     * {@code .} and {@code ..} gone), so that one file isn't two ids to the policy and the allowed-models list, and
     * {@code /m/./a.gguf} can't get round a rule on {@code /m/a.gguf}; where that can't be read (the file gone since),
     * the path made absolute and normalised.
     */
    static String id(String resolved) {
        if (!ModelReferences.isPath(resolved)) return resolved;
        Path p = Path.of(resolved);
        try { return p.toRealPath().toString(); }
        catch (IOException | RuntimeException e) { return p.toAbsolutePath().normalize().toString(); }
    }

    /**
     * Whether {@code allowed} lists the model whose id is {@code id} by a path that names the same file ({@link #id}):
     * a list may give a path as the server lists it, not as its real path. Only for an id that is an absolute path.
     */
    private static boolean listedByPath(Set<String> allowed, String id) {
        try { if (!Path.of(id).isAbsolute()) return false; }
        catch (InvalidPathException e) { return false; }
        for (String m : allowed) if (m != null && !AllowedModelsFile.sha256(m) && id(m).equals(id)) return true;
        return false;
    }

    /** What was decided of an action, with the action as it was decided: its SHA-256 where one was read. */
    private record Decided(Action action, ApiError outcome) {}

    /** A 503's message where the plugin's allowed-models list failed. */
    private static final String UNLISTED = "the server couldn't check its list of the models it runs just now";

    /** {@code sha256}'s answer, or null where it fails: not known. */
    private static String digest(Supplier<String> sha256) {
        try { return sha256.get(); }
        catch (RuntimeException e) { return null; }
    }

    private Decided decideNow(Caller caller, String kind, String id, Supplier<String> sha256) {
        // a policy or a recorder may read the hash from the action: it is the file's, whatever else is decided
        boolean read = policy != null || recorder != null;
        Action action = new Action(kind, id, read ? digest(sha256) : null);
        // every context is identified before it decides
        if (caller == null) return new Decided(action, unidentified());
        // a plugin's calls, which no request's identification refused: held to the records as requests are
        if (refusingForRecords()) return new Decided(action, recordsUnavailable());
        Set<String> allowed = null;
        if (file != null) {
            allowed = file.current();
            if (allowed == null)
                return new Decided(action,
                        unavailable("the server's list of the models it runs can't be read just now"));
        } else if (list != null) {
            try { allowed = call(list, () -> list.supplier().allowedModels()); }
            catch (Exception e) {
                failed(list, "listing the allowed models", e);
                return new Decided(action, unavailable(UNLISTED));
            }
            if (allowed == null) {
                failed(list, "listing the allowed models", null);
                return new Decided(action, unavailable(UNLISTED));
            }
        }
        if (allowed != null && !allowed.contains(id) && !listedByPath(allowed, id)) {
            if (!read && allowed.stream().anyMatch(m -> m != null && AllowedModelsFile.sha256(m)))
                action = new Action(kind, id, digest(sha256));
            if (action.sha256() == null || !allowed.contains(action.sha256()))
                return new Decided(action, refused("this model isn't one this server runs for its callers"));
        }
        if (policy == null) return new Decided(action, CallContext.ALLOWED);
        Action asked = action;
        Decision d;
        try { d = call(policy, () -> policy.supplier().decide(caller, asked)); }
        catch (Exception e) {
            failed(policy, "deciding", e);
            return new Decided(action, unavailable("the server couldn't decide on the request just now"));
        }
        if (d == null) {
            failed(policy, "deciding", null);
            return new Decided(action, unavailable("the server couldn't decide on the request just now"));
        }
        return new Decided(action, d.allowed() ? CallContext.ALLOWED : refused(d.reason()));
    }

    private static ApiError refused(String reason) {
        return new ApiError(403, "permission_error", reason, null, "forbidden");
    }

    private static ApiError unavailable(String message) {
        return new ApiError(503, "server_error", message, null, null);
    }

    // ---- record ----

    /** Whether requests are refused now, as their records can't be written and the server waits for them. */
    boolean refusingForRecords() { return recordWait && recordsFailing.get(); }

    /** A 503 while records can't be written ({@link #refusingForRecords}). */
    static ApiError recordsUnavailable() {
        return unavailable("the server can't keep its records just now");
    }

    /**
     * Records {@code event}: waiting for it, within the time limit, when the settings say, else on the records' own
     * thread; nothing without a recorder. A record that fails is logged, once a run of them; as is one dropped, for a
     * full queue or as the server is stopping ({@link #close}).
     */
    void record(Event event) {
        if (recorder == null) return;
        if (recordWait) {
            try {
                call(recorder, () -> { recorder.supplier().record(event); return null; });
                recorded();
            } catch (Exception e) {
                if (calls.isShutdown()) stopping();   // closed before it was written or while it was: not the plugin's failure
                else recordFailed(e);
            }
            return;
        }
        try {
            records.execute(() -> {
                Thread.currentThread().setContextClassLoader(recorder.loader());
                try { recorder.supplier().record(event); recorded(); }
                catch (Exception | LinkageError | AssertionError e) { recordFailed(e); }
            });
        } catch (RejectedExecutionException e) {
            if (records.isShutdown()) stopping();
            else if (recordsDropped.compareAndSet(false, true))
                log.accept("records are coming faster than plugin " + recorder.plugin() + " writes them: dropping "
                        + "records until it catches up");
        }
    }

    /** Logs, once, a record dropped as the server is stopping ({@link #close}). */
    private void stopping() {
        if (recordsDropped.compareAndSet(false, true))
            log.accept("the server is stopping: a record made after plugin " + recorder.plugin() + "'s last one is dropped");
    }

    private void recorded() {
        recordsDropped.set(false);
        if (recordsFailing.compareAndSet(true, false))
            log.accept("plugin " + recorder.plugin() + " records again" + (recordWait ? ": requests are answered" : ""));
    }

    private void recordFailed(Throwable e) {
        if (recordsFailing.compareAndSet(false, true))
            log.accept("plugin " + recorder.plugin() + " failed recording a request: " + why(e)
                    + (recordWait ? "; requests are refused (503) until a record is written" : ""));
    }

    // ---- calls ----

    /**
     * {@code c}, on a thread of its own with its plugin's class loader, within the time limit.
     *
     * @throws TimeoutException past it (the call interrupted), and whatever {@code c} throws
     */
    private <T> T call(Supplied<?> s, Callable<T> c) throws Exception {
        Future<T> f;
        try {
            f = calls.submit(() -> {
                Thread.currentThread().setContextClassLoader(s.loader());
                return c.call();
            });
        } catch (RejectedExecutionException e) { throw new IllegalStateException("the server is closing", e); }
        try { return f.get(timeout.toNanos(), TimeUnit.NANOSECONDS); }
        catch (TimeoutException e) {
            f.cancel(true);
            throw new TimeoutException("no answer within " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception x) throw x;
            throw new IllegalStateException(e.getCause());
        }
    }

    /** Logs a supplier's failure on one line: its exception, or a null answer. Never what the request held. */
    private void failed(Supplied<?> s, String doing, Throwable e) {
        log.accept("plugin " + s.plugin() + " failed " + doing + ": " + (e == null ? "it answered null" : why(e)));
    }

    private static String why(Throwable e) { return HostedPlugin.Log.oneLine(e.toString()); }

    /** Stops calling the suppliers; a record still queued is written first, within the time limit. */
    @Override public void close() {
        if (records != null) {
            records.shutdown();
            try { records.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (calls != null) calls.shutdownNow();
    }
}
