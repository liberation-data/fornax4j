package org.fornax4j.server;

import org.fornax4j.api.plugin.AccessPolicy;
import org.fornax4j.api.plugin.Action;
import org.fornax4j.api.plugin.AllowedModels;
import org.fornax4j.api.plugin.Caller;
import org.fornax4j.api.plugin.Decision;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.plugin.IdentificationRefusedException;
import org.fornax4j.api.plugin.Identifier;
import org.fornax4j.api.plugin.RequestHead;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.api.plugin.UsageRecorder;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelReferences;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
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
import java.util.concurrent.ConcurrentHashMap;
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
 * per request ({@link AccessEngines}, and {@link GatedProviders} for the plugins' calls, at each call); its record as
 * it is answered, and, waiting for records, a {@link Event.Outcome#STARTED} one before each action allowed runs.
 *
 * <p>Every decision is taken in a context ({@link CallContext}): a request's, a plugin's call's, or the server's own
 * ({@link #SERVER}). Work that reaches the rules in none is refused ({@link #decideHere}) and its call site logged, so
 * a new path that hops threads without its request's context fails closed rather than running undecided.
 */
final class Access implements AutoCloseable {
    /** How long a supplier may take to answer, unless the settings say. */
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);
    /** The caller of a request to a server with no keys. */
    static final String OPEN = "(open)";
    /** The caller of the server's own work, with no request behind it ({@link CallContext#server}). */
    static final Caller SERVER = Caller.of("(server)");
    /**
     * The most records waiting to be written off the requests' threads: past it, a record is dropped, which counts as a
     * record failed (logged once a run of them).
     */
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

    /**
     * The most calls to one supplier that may be running at once, those past their time limit included: a call past
     * its limit is answered 503 but may go on running (a supplier that ignores its interrupt), so past this many a call
     * is refused (503) at once, until some end, rather than each request leaving one more behind.
     */
    static final int MAX_IN_FLIGHT = 64;

    /**
     * A plugin's supplier for a point: its plugin's name and class loader, which it is called with, and the calls to it
     * running now ({@link #MAX_IN_FLIGHT}).
     */
    private record Supplied<T>(String plugin, T supplier, ClassLoader loader, java.util.concurrent.Semaphore inFlight) {
        Supplied(String plugin, T supplier, ClassLoader loader) {
            this(plugin, supplier, loader, new java.util.concurrent.Semaphore(MAX_IN_FLIGHT));
        }
    }

    /**
     * No extension points: the server as it was. Its settings made here, not {@link Settings#NONE}, which reads
     * {@link #DEFAULT_TIMEOUT}: where the settings are made first, that read starts this class, whose {@code NONE} would
     * otherwise find {@link Settings#NONE} not yet made.
     */
    static final Access NONE = new Access(null, null, null, null, null,
            new Settings(Names.NONE, null, DEFAULT_TIMEOUT, false), s -> {});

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
    /** The call sites that reached the rules with no context, each logged once ({@link #decideHere}). */
    private final Set<String> contextless = ConcurrentHashMap.newKeySet();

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
        Duration t = s.timeout();
        var id = supplied(plugins, n.caller(), "caller", "identifier", ServerPlugin::identifier, t);
        var policy = supplied(plugins, n.decision(), "decision", "accessPolicy", ServerPlugin::accessPolicy, t);
        var recorder = supplied(plugins, n.record(), "record", "usageRecorder", ServerPlugin::usageRecorder, t);
        var list = supplied(plugins, n.allowedModels(), "allowed-models", "allowedModels", ServerPlugin::allowedModels, t);
        AllowedModelsFile file = s.allowedModelsFile() == null ? null : new AllowedModelsFile(s.allowedModelsFile(), log, nanos);
        for (var named : java.util.List.of(Optional.ofNullable(id), Optional.ofNullable(policy),
                Optional.ofNullable(recorder), Optional.ofNullable(list)))
            named.ifPresent(x -> log.accept("plugin " + x.plugin() + " supplies the server's "
                    + (x == id ? "caller" : x == policy ? "decision" : x == recorder ? "record" : "allowed-models")));
        return new Access(id, policy, recorder, list, file, s, log);
    }

    /**
     * {@code name}'s supplier for {@code point}, by {@code get} ({@code method}), asked within {@code timeout} on a
     * thread of its own: one that doesn't answer in time stops the start, as one that throws does. Null for no name.
     */
    private static <T> Supplied<T> supplied(java.util.List<Plugins.Loaded> plugins, String name, String point,
                                            String method, Function<ServerPlugin, Optional<T>> get, Duration timeout) {
        if (name == null) return null;
        Plugins.Loaded l = plugins.stream().filter(p -> p.name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("the server's settings name plugin " + name + " for its "
                        + point + ", and none of its plugins is named " + name + ": it doesn't start without it"));
        Optional<T> given;
        var asked = new java.util.concurrent.FutureTask<Optional<T>>(() -> {
            Thread.currentThread().setContextClassLoader(l.loader);
            return get.apply(l.plugin);
        });
        Thread.ofVirtual().name("fornax-access-" + point).start(asked);
        try { given = asked.get(timeout.toNanos(), TimeUnit.NANOSECONDS); }
        catch (TimeoutException e) {
            asked.cancel(true);
            throw new IllegalArgumentException("plugin " + name + " didn't give the server's " + point + " ("
                    + method + "()) within " + timeout.toMillis() + " ms: the server doesn't start without it");
        } catch (InterruptedException e) {
            asked.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("interrupted asking plugin " + name + " for the server's " + point, e);
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (!(c instanceof RuntimeException || c instanceof LinkageError)) throw new IllegalStateException(c);
            throw new IllegalArgumentException("plugin " + name + " failed giving the server's " + point + " ("
                    + method + "()): " + HostedPlugin.Log.oneLine(c.toString()), c);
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
    static Caller byKey(String key) { return Caller.of(key == null ? OPEN : key); }

    /** The caller of the calls a plugin makes on its own, with no request behind them. */
    static Caller plugin(String name) { return Caller.of("(plugin " + name + ")", null, Map.of("plugin", name)); }

    // ---- caller ----

    /**
     * Who sent the request, by the plugin that identifies callers.
     *
     * @throws ApiError a 401 when it knows no one, a 503 when it throws or doesn't answer in time, each generic; and the
     *                  401 or 403 it refused with ({@link IdentificationRefusedException}), with its reason and challenge
     */
    Caller identify(RequestHead head) {
        Caller c;
        try { c = call(identifier, () -> identifier.supplier().identify(head)); }
        catch (IdentificationRefusedException e) { throw ApiError.refusedBy(e); }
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
     * Decides {@code kind} on the model {@code id} for {@code context}'s caller, by plugin {@code via} (null for the
     * server's routes and its own work): once in a request's context, at each call in a plugin's
     * ({@link CallContext}); the allowed-models list first, then the policy. Waiting for records, an action allowed
     * has a {@link Event.Outcome#STARTED} record written before it runs, and is refused (503) where that can't be.
     * {@code sha256} gives the model file's SHA-256, or null; asked at most once, and only
     * where it is read: with a policy or a recorder, which may read it from the action, or where the allowed-models list
     * doesn't have the id and has a SHA-256 on it. So a list of ids alone never has a model's file hashed.
     *
     * @throws ApiError a 403 for a refusal, with the policy's reason or the list's; a 503 where a supplier failed, didn't
     *                  answer in time, or gave null, or the allowed-models file isn't good, and while a server that
     *                  waits for its records can't write them ({@link #refusingForRecords}), or its STARTED record
     */
    void decide(CallContext context, String kind, String id, String via, Supplier<String> sha256, Engines engines) {
        ApiError kept = context.decided(Action.of(kind, id, null, via));
        if (kept == null) {
            Decided d = decideNow(context.caller(), kind, id, via, sha256, engines);
            ApiError outcome = d.outcome();
            // waiting for records: one that says it runs, before it runs, or it doesn't
            if (outcome == CallContext.ALLOWED && recordWait && recorder != null
                    && !recordNow(Event.started(context.caller(), d.action(), context.started())))
                outcome = recordsUnavailable();
            kept = context.decide(d.action(), outcome);
        }
        if (kept != CallContext.ALLOWED) throw kept;
    }

    /**
     * {@link #decide(CallContext, String, String, String, Supplier, Engines)} on the model {@code model} names: by its id as
     * {@code engines} resolve it ({@link Engines#canonical}), a path on disk by its real path ({@link #id}), and its
     * file's SHA-256 as {@code engines} read it ({@link Engines#digest}) from the name as resolved, so that a file in
     * the Hugging Face cache is still known by its blob's name. What both gates ask, the routes' ({@link AccessEngines})
     * and the plugins' ({@link GatedProviders}).
     */
    String decide(CallContext context, String kind, Engines engines, String model, String via) {
        String resolved = engines.canonical(model);
        String id = id(resolved, engines);
        decide(context, kind, id, via, () -> engines.digest(resolved), engines);
        return ModelReferences.isPath(resolved) ? id : model;
    }

    /**
     * The name {@link #decide(CallContext, String, Engines, String, String)} gives {@code model} to run by, without
     * deciding anything: a path's real path ({@link #id(String)}), else {@code model} as given. So a handle opened on a
     * model holds the name its calls are each decided by, and the engines load the file decided, not one a link
     * names by then ({@link GatedProviders}).
     */
    static String runBy(Engines engines, String model) {
        String resolved = engines.canonical(model);
        return ModelReferences.isPath(resolved) ? id(resolved) : model;
    }

    /**
     * The id {@code resolved} is decided by: a path's real path ({@link #id(String)}); a Hugging Face reference in one
     * form however it is spelled ({@link #referenceId}); else as it is.
     */
    static String id(String resolved, Engines engines) {
        if (ModelReferences.isPath(resolved)) return id(resolved);
        return referenceId(resolved, engines);
    }

    /**
     * A reference ({@code owner/repo[@revision][:tag]}) in the one form it is decided by, so that one file named
     * another way can't get round a rule on it: its {@code owner/repo} in lower case (the Hub doesn't tell them apart),
     * without {@code @main} (the default); and its tag the path in the repo of the file it picks, where the Hugging Face
     * cache has it ({@code :Q4_K_M}, {@code :q4_k_m}, {@code :FILE.gguf} and no tag, for a repo of one model, all one
     * id), read from the disk alone. A model not in the cache keeps its tag, a quant in lower case (as it is matched in
     * any case) and a file's name as given. A catalogue id, or a name that isn't a reference, is as it is.
     */
    static String referenceId(String resolved, Engines engines) {
        if (resolved == null || ModelCatalog.byName(resolved).isPresent()) return resolved;
        var parsed = ModelRef.tryParse(resolved);
        if (parsed.isEmpty()) return resolved;
        ModelRef r = parsed.get();
        String revision = "main".equals(r.revision()) ? null : r.revision();
        ModelRef plain = new ModelRef(r.repo(), revision, r.tag());
        String tag = r.tag();
        java.nio.file.Path file;
        try { file = engines.file(plain.toString()); }
        catch (RuntimeException e) { file = null; }
        String inRepo = file == null ? null : pathInSnapshot(file);
        if (inRepo != null) tag = inRepo;
        else if (tag != null && !tag.contains(".")) tag = tag.toLowerCase(Locale.ROOT);
        return new ModelRef(r.repo().toLowerCase(Locale.ROOT), revision, tag).toString();
    }

    /** The file's path in its repo, where it is in a Hugging Face cache's snapshot ({@code snapshots/COMMIT/...}); else null. */
    private static String pathInSnapshot(java.nio.file.Path file) {
        java.nio.file.Path p = file.toAbsolutePath().normalize();
        for (int i = p.getNameCount() - 3; i >= 0; i--)
            if (p.getName(i).toString().equals("snapshots"))
                return p.subpath(i + 2, p.getNameCount()).toString().replace(java.io.File.separatorChar, '/');
        return null;
    }

    /**
     * {@link #decide(CallContext, String, Engines, String, String)} in this thread's context, for the server's routes
     * (no plugin's call). With none, refused: a 503, its call site logged once. The server sets a context around all
     * its work, a request's and its own ({@link CallContext#server}), so work with none has lost the one it ran for,
     * on a thread it hopped to, and isn't run undecided.
     *
     * @return the name to run the model by: a path's real path, as decided, so that the engines load the file decided
     *         and not one a link names by then; else {@code model} as given
     */
    String decideHere(String kind, Engines engines, String model) {
        CallContext context = CallContext.current();
        if (context == null) {
            String site = callSite();
            if (contextless.add(site))
                log.accept("a " + kind + " reached the access rules with no request or server context, at " + site
                        + ": refused (503)");
            throw unavailable("the server couldn't decide on the request just now");
        }
        return decide(context, kind, engines, model, null);
    }

    /** The first frame outside the gates: where work with no context came from. */
    private static String callSite() {
        return StackWalker.getInstance().walk(frames -> frames
                .filter(f -> !f.getClassName().equals(Access.class.getName())
                        && !f.getClassName().equals(AccessEngines.class.getName())
                        && !(f.getClassName().equals(FornaxServer.class.getName()) && f.getMethodName().equals("gate")))
                .findFirst()
                .map(f -> f.getClassName() + "." + f.getMethodName() + ":" + f.getLineNumber())
                .orElse("(unknown)"));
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

    /**
     * Whether {@code allowed} lists the model whose id is {@code id} by a reference spelled another way
     * ({@link #referenceId}): a list may give one as it was pulled.
     */
    private static boolean listedByReference(Set<String> allowed, String id, Engines engines) {
        if (engines == null || ModelRef.tryParse(id).isEmpty()) return false;
        for (String m : allowed)
            if (m != null && !AllowedModelsFile.sha256(m) && !ModelReferences.isPath(m) && ModelRef.tryParse(m).isPresent()
                    && id.equals(referenceId(m, engines))) return true;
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

    private Decided decideNow(Caller caller, String kind, String id, String via, Supplier<String> sha256,
                              Engines engines) {
        // a policy or a recorder may read the hash from the action: it is the file's, whatever else is decided
        boolean read = policy != null || recorder != null;
        Action action = Action.of(kind, id, read ? digest(sha256) : null, via);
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
        if (allowed != null && !allowed.contains(id) && !listedByPath(allowed, id)
                && !listedByReference(allowed, id, engines)) {
            if (!read && allowed.stream().anyMatch(m -> m != null && AllowedModelsFile.sha256(m)))
                action = Action.of(kind, id, digest(sha256), via);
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
            recordNow(event);
            return;
        }
        try {
            // each within the time limit, so one that hangs is a record failed, not every record after it stopped
            records.execute(() -> {
                try { call(recorder, () -> { recorder.supplier().record(event); return null; }); recorded(); }
                catch (Exception | LinkageError | AssertionError e) {
                    if (calls.isShutdown()) stopping();
                    else recordFailed(e);
                }
            });
        } catch (RejectedExecutionException e) {
            if (records.isShutdown()) stopping();
            else recordFailed(new IllegalStateException("records are coming faster than it writes them: "
                    + RECORD_QUEUE + " waiting; this one is dropped"));
        }
    }

    /** Writes {@code event} and waits for it, within the time limit: whether it was written. */
    private boolean recordNow(Event event) {
        try {
            call(recorder, () -> { recorder.supplier().record(event); return null; });
            recorded();
            return true;
        } catch (Exception e) {
            if (calls.isShutdown()) stopping();   // closed before it was written or while it was: not the plugin's failure
            else recordFailed(e);
            return false;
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
        if (!s.inFlight().tryAcquire())
            throw new IllegalStateException(MAX_IN_FLIGHT + " calls to it are still running, past their time limit");
        AtomicBoolean ran = new AtomicBoolean(), released = new AtomicBoolean();
        Runnable release = () -> { if (released.compareAndSet(false, true)) s.inFlight().release(); };
        Future<T> f;
        try {
            f = calls.submit(() -> {
                ran.set(true);
                try {
                    Thread.currentThread().setContextClassLoader(s.loader());
                    return c.call();
                } finally { release.run(); }
            });
        } catch (RejectedExecutionException e) {
            release.run();
            throw new IllegalStateException("the server is closing", e);
        }
        try { return f.get(timeout.toNanos(), TimeUnit.NANOSECONDS); }
        catch (TimeoutException e) {
            stop(f, ran, release);
            throw new TimeoutException("no answer within " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            stop(f, ran, release);
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception x) throw x;
            throw new IllegalStateException(e.getCause());
        }
    }

    /**
     * Cancels {@code f}, interrupting its call; one cancelled before it began never runs, so its place among the calls
     * in flight is given back here; one running gives it back as it ends.
     */
    private static void stop(Future<?> f, AtomicBoolean ran, Runnable release) {
        f.cancel(true);
        if (!ran.get()) release.run();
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
