package org.fornax4j.server;

import org.fornax4j.Gate;
import org.fornax4j.Resolved;
import org.fornax4j.api.plugin.AccessPolicy;
import org.fornax4j.api.plugin.Action;
import org.fornax4j.api.plugin.Caller;
import org.fornax4j.api.plugin.Decision;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.plugin.IdentificationRefusedException;
import org.fornax4j.api.plugin.Identifier;
import org.fornax4j.api.plugin.RequestHead;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.api.plugin.UsageRecorder;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.internal.CallScope;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.InstantSource;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The server's extension points for an organisation's own rules and records, each a plugin's where the server's
 * settings name one for it ({@link Settings}): who a request is for ({@link Identifier}; by default the name of the API
 * key it carries), whether they may ({@link AccessPolicy}; by default yes), and what was done ({@link UsageRecorder};
 * by default nothing is recorded); and the allowed-models file, read once at start, which only the models it lists
 * pass, whatever the policy says.
 *
 * <p>With a policy, a recorder or the file, the server sets its runtime's {@link Gate} to {@link #check}, which decides
 * on each model as the runtime resolves it, before anything is downloaded, loaded or read, for the call bound on the
 * thread ({@link Call}, through {@link CallScope}): a request's, the server's own work's, or a plugin's. The policy is
 * asked once per call for each action on each model. With a policy or a recorder, work that reaches the gate bound to
 * no call is refused, and where it came from logged once, so a path that hops threads without its call fails closed;
 * with the allowed-models file alone, which doesn't depend on who asks, it is decided on by the file. With none of
 * them, no gate is set and the server works as it did.
 *
 * <p>Each call to a plugin's supplier is bounded by {@link #TIMEOUT}, on a thread of its own with its plugin's class
 * loader, and fails closed: a caller that can't be identified, or an action that can't be decided, is answered 503 with
 * a generic message.
 */
final class Access implements AutoCloseable {
    static final Duration TIMEOUT = AccessPolicy.TIME_LIMIT;
    /** The records waiting to be written: past it, one is dropped and counted ({@link UsageRecorder#dropped}). */
    static final int RECORD_QUEUE = 10_000;
    /** The calls to one supplier running at once, those past their time limit included, past which a call is a 503. */
    static final int MAX_IN_FLIGHT = 64;
    /** The caller of a request to a server with no keys. */
    static final String OPEN = "(open)";
    /** The caller of the server's own work, with no request behind it. */
    static final Caller SERVER = Caller.of("(server)");

    /**
     * The plugin named for each point, null for none, and the allowed-models file, null for none.
     */
    record Settings(String caller, String decision, String record, Path allowedModels) {
        static final Settings NONE = new Settings(null, null, null, null);

        /**
         * These settings with {@code other}'s where these have none.
         *
         * @throws IllegalArgumentException for a point the two name different plugins for
         */
        Settings with(Settings other) {
            return new Settings(one("caller", caller, other.caller), one("decision", decision, other.decision),
                    one("record", record, other.record), allowedModels != null ? allowedModels : other.allowedModels);
        }

        private static String one(String point, String a, String b) {
            if (a != null && b != null && !a.equals(b))
                throw new IllegalArgumentException("the server's settings name two plugins for its " + point + ": " + a
                        + " and " + b + "; name one");
            return a != null ? a : b;
        }
    }

    /** A plugin's supplier: its plugin's name and class loader, and the calls to it running now. */
    record Supplied<T>(String plugin, T supplier, ClassLoader loader, Semaphore inFlight) {}

    /** No extension points: the server as it was. */
    static final Access NONE = new Access(null, null, null, null, InstantSource.system(), s -> {});

    private final Supplied<Identifier> identifier;
    private final Supplied<AccessPolicy> policy;
    private final Supplied<UsageRecorder> recorder;
    /** The models the allowed-models file lists; null without one. */
    private final Set<String> allowed;
    private final InstantSource clock;
    private final Consumer<String> log;
    private final ExecutorService calls;
    private final ThreadPoolExecutor records;
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicBoolean recordsFailing = new AtomicBoolean();
    /** Where work bound to no call came from, each logged once. */
    private final Set<String> unbound = ConcurrentHashMap.newKeySet();
    /** Opened once the recorder's plugin has started ({@link #started}), or as this closes: records wait for it. */
    private final java.util.concurrent.CountDownLatch recorderReady = new java.util.concurrent.CountDownLatch(1);
    /** Whether the recorder's plugin has started: else a record waiting as this closes isn't given. */
    private volatile boolean recorderStarted;

    private Access(Supplied<Identifier> identifier, Supplied<AccessPolicy> policy, Supplied<UsageRecorder> recorder,
                   Set<String> allowed, InstantSource clock, Consumer<String> log) {
        this.identifier = identifier;
        this.policy = policy;
        this.recorder = recorder;
        this.allowed = allowed;
        this.clock = clock;
        this.log = log;
        boolean any = identifier != null || policy != null || recorder != null;
        this.calls = any ? Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("fornax-access-", 0).factory()) : null;
        this.records = recorder == null ? null : new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(RECORD_QUEUE), r -> {
                    Thread t = new Thread(r, "fornax-access-records");
                    t.setDaemon(true);
                    return t;
                });
    }

    /**
     * The extension points {@code s} names, from {@code plugins}, and the allowed-models file, read; {@link #NONE} for
     * none.
     *
     * @throws IllegalArgumentException naming the plugin and the point, for a plugin named that the server hasn't, or
     *                                  that supplies nothing for it, or doesn't within the time limit; and naming the
     *                                  file, for an allowed-models file that can't be read, isn't safe or is malformed
     */
    static Access of(Settings s, List<Plugins.Loaded> plugins, InstantSource clock, Consumer<String> log) {
        if (s.caller() == null && s.decision() == null && s.record() == null && s.allowedModels() == null) return NONE;
        var id = supplied(plugins, s.caller(), "caller", ServerPlugin::identifier, log);
        var policy = supplied(plugins, s.decision(), "decision", ServerPlugin::accessPolicy, log);
        var recorder = supplied(plugins, s.record(), "record", ServerPlugin::usageRecorder, log);
        Set<String> allowed = s.allowedModels() == null ? null : allowedModels(s.allowedModels(), p -> ApiKeys.read(p),
                ApiKeys.processUid(), log);
        return new Access(id, policy, recorder, allowed, clock, log);
    }

    private static <T> Supplied<T> supplied(List<Plugins.Loaded> plugins, String name, String point,
                                            Function<ServerPlugin, Optional<T>> get, Consumer<String> log) {
        if (name == null) return null;
        Plugins.Loaded l = plugins.stream().filter(p -> p.name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("the server's settings name plugin " + name + " for its "
                        + point + ", and none of its plugins is named " + name + ": it doesn't start without it"));
        var asked = new java.util.concurrent.FutureTask<Optional<T>>(() -> {
            Thread.currentThread().setContextClassLoader(l.loader);
            return get.apply(l.plugin);
        });
        Thread.ofVirtual().name("fornax-access-" + point).start(asked);
        Optional<T> given;
        try { given = asked.get(TIMEOUT.toNanos(), TimeUnit.NANOSECONDS); }
        catch (TimeoutException | InterruptedException e) {
            asked.cancel(true);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalArgumentException("plugin " + name + " didn't give the server's " + point + " in time: the "
                    + "server doesn't start without it");
        } catch (ExecutionException e) {
            throw new IllegalArgumentException("plugin " + name + " failed giving the server's " + point + ": "
                    + HostedPlugin.Log.oneLine(String.valueOf(e.getCause())), e.getCause());
        }
        if (given == null || given.isEmpty())
            throw new IllegalArgumentException("the server's settings name plugin " + name + " for its " + point
                    + ", which it doesn't supply");
        log.accept("plugin " + name + " supplies the server's " + point);
        return new Supplied<>(name, given.get(), l.loader, new Semaphore(MAX_IN_FLIGHT));
    }

    /**
     * The allowed-models file's models: one to a line, each a model's id as {@code GET /v1/models} lists it, or the
     * SHA-256 of its main file as {@code sha256sum} prints it (kept in lower case); blank lines and those starting
     * {@code #} skipped. It says what runs, so it is held to the keys file's rule ({@link OwnedFile#unsafe}).
     *
     * @throws IllegalArgumentException naming the file, for one that can't be read, isn't regular, is over 1 MiB,
     *                                  isn't safe, or has a line with a control character in it
     */
    static Set<String> allowedModels(Path file, KeysFile.Reader reader, int uid, Consumer<String> log) {
        String name = "the allowed-models file " + file;
        String irregular = KeysFile.notRegular(file);
        if (irregular != null) throw new IllegalArgumentException(name + " " + irregular.replace("a keys file", "an allowed-models file"));
        byte[] bytes;
        try { bytes = reader.read(file); }
        catch (IOException e) { throw new IllegalArgumentException(name + " " + OwnedFile.reason(e)); }
        catch (IllegalArgumentException e) {   // over the read's 1 MiB
            throw new IllegalArgumentException(name + " is malformed: "
                    + e.getMessage().replace("a keys file", "an allowed-models file"));
        }
        String unsafe = OwnedFile.unsafe(file, uid, OwnedFile.ALLOWED_MODELS);
        if (unsafe != null) throw new IllegalArgumentException(name + " " + unsafe);
        Set<String> out = new java.util.LinkedHashSet<>();
        String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\r?\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (line.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException(name + " is malformed: line " + (i + 1) + " has a control character in it");
            out.add(sha256(line) ? line.toLowerCase(Locale.ROOT) : line);
        }
        log.accept("allowed models: " + out.size() + (out.isEmpty() ? " (none: every model is refused)" : ""));
        return Set.copyOf(out);
    }

    private static boolean sha256(String s) {
        return s.length() == 64 && s.chars().allMatch(c -> c < 0x80 && Character.digit(c, 16) >= 0);
    }

    /**
     * The plugins that supply a point, each once, in the order they start, before the server's own work and the other
     * plugins: the policy's first, as what the others' starts ask of models is decided by it, then the recorder's, then
     * the identifier's.
     */
    List<String> suppliers() {
        return java.util.stream.Stream.of(policy, recorder, identifier).filter(java.util.Objects::nonNull)
                .map(Supplied::plugin).distinct().toList();
    }

    /**
     * That plugin {@code name} has started: the recorder's is given its records from then on, those of the calls made
     * before (another supplier's start's) included.
     */
    void started(String name) {
        if (recorder != null && recorder.plugin().equals(name)) {
            recorderStarted = true;
            recorderReady.countDown();
        }
    }

    /** Whether any point is set: else the server is as it was, and binds no call. */
    boolean active() { return this != NONE; }

    /** Whether a plugin identifies callers, in place of the API keys. */
    boolean identifies() { return identifier != null; }

    /** Whether models are decided on, or recorded: whether the server sets its runtime's gate to {@link #check}. */
    boolean gates() { return policy != null || recorder != null || allowed != null; }

    // ---- calls ----

    /**
     * One call to the server, bound on the threads its work runs on ({@link CallScope}): a request's, or the server's
     * own work's, or a plugin's start. What its decisions are taken for, each kept for the rest of it.
     */
    static final class Call {
        /** The rules it is a call under: what tells whether its caller may know of a model ({@link #knowing}). */
        final Access access;
        final Caller caller;
        final String id;
        final Instant started;
        /** What it decided on, in order, each with whether the policy was asked about it ({@link Event#asked}). */
        final List<Decided> actions = new CopyOnWriteArrayList<>();
        /**
         * The policy's answer on each action, kept for the rest of it: the policy sees only the caller, fixed for a
         * call, and the action, which a record compares by value, so it is asked once for each. The allowed-models file
         * is asked every time instead ({@link #passesTheList}), as what it lets through grows within a call.
         */
        private final Map<Action, RuntimeException> decided = new ConcurrentHashMap<>();
        /** The actions the allowed-models file refused, each entered in what it decided on once ({@link #enter}). */
        private final Set<Action> notListed = ConcurrentHashMap.newKeySet();
        volatile boolean refused;
        /** Whether its reply failed once its status had gone out (a stream's error event): not answered in full. */
        volatile boolean failedMidReply;

        /**
         * Whether the policy failed (a 503) on its {@code observe} ({@link Access#observes}), which its reply was
         * answered without rather than failing for, as {@code /health} and the estimate are: so its record says it
         * failed, though its status is a 200. Read from its answers as its record is made, not set as they are given,
         * so each way a record is made reads it alike. Only the {@code observe}: a listing that leaves out a model the
         * policy failed on is recorded as it always was.
         */
        boolean undecided() {
            return decided.entrySet().stream().anyMatch(d -> d.getKey().kind().equals("observe")
                    && d.getValue() instanceof ApiError e && e.status == 503);
        }

        Call(Access access, Caller caller, String id, Instant started) {
            this.access = access;
            this.caller = caller;
            this.id = id;
            this.started = started;
        }

        /**
         * The decides on it between entering ({@link #enter}) and their hand-over to the policy being final
         * ({@link #settled}); or {@link #ENDED}, once it has ended ({@link #end}), from when none enters. One number,
         * changed by compare-and-set, so a decide can't enter between its end and the snapshot its record is made of.
         */
        private final AtomicInteger open = new AtomicInteger();
        private static final int ENDED = Integer.MIN_VALUE;
        /** What {@link #end} waits on for the decides open to settle. */
        private final Object settling = new Object();

        /** Adds {@code action} to what it decided on, not yet asked of the policy, outside any decide (a test's). */
        Decided add(Action action) {
            Decided d = new Decided(action, () -> {});
            actions.add(d);
            return d;
        }

        /**
         * A decide on {@code action}, entered: the action added to what it decided on, not yet asked of the policy,
         * and counted as open until its hand-over is final ({@link #settled}, which its {@link HandOver} calls). Null
         * once it has ended ({@link #end}): the decide then neither adds its action nor asks the policy.
         */
        Decided enter(Action action) {
            for (int n; (n = open.get()) != ENDED; ) {
                if (!open.compareAndSet(n, n + 1)) continue;
                Decided d = new Decided(action, this::settled);
                actions.add(d);
                return d;
            }
            return null;
        }

        /** A decide that entered ({@link #enter}) has its hand-over final. */
        private void settled() {
            if (open.decrementAndGet() == 0) synchronized (settling) { settling.notifyAll(); }
        }

        /**
         * Ends it, as its request or its work ends, before its record is made: no decide enters after
         * ({@link #enter}). The decides open now are waited for until each has added its action and its hand-over is
         * final, which its time limit bounds ({@link Access#TIMEOUT}): so what {@link #actions} holds after is all it will
         * ever hold, each marked as it was asked. Once ended, at once.
         */
        void end() {
            boolean interrupted = false;
            try {
                for (int n; (n = open.get()) != ENDED; ) {
                    if (n == 0) {
                        if (open.compareAndSet(0, ENDED)) return;
                        continue;
                    }
                    synchronized (settling) {
                        if (open.get() > 0) {
                            try { settling.wait(); }
                            catch (InterruptedException e) { interrupted = true; }   // bounded: waited for all the same
                        }
                    }
                }
            } finally { if (interrupted) Thread.currentThread().interrupt(); }
        }

        /** What binds it, with its caller's key ({@link CallScope#of}), on the thread its work runs on. */
        CallScope.Bound bound() { return new CallScope.Bound(CallScope.of("caller", caller.name()), this); }
    }

    /** An action a call decided on, and its hand-over to the policy: {@link Event#asked} if it {@link HandOver#began}. */
    static final class Decided {
        final Action action;
        final HandOver handOver;

        /** @param settled called once, as its hand-over is final */
        Decided(Action action, Runnable settled) {
            this.action = action;
            this.handOver = new HandOver(settled);
        }
    }

    /**
     * A call's hand-over to a supplier's thread, decided once: either that thread begins it, and the supplier is
     * called, or its caller gives up on it first (past the time limit, or the server closing), and it is never called.
     */
    static final class HandOver {
        private static final int WAITING = 0, BEGUN = 1, GIVEN_UP = 2;
        private final AtomicInteger state = new AtomicInteger(WAITING);
        private final Runnable settled;

        HandOver() { this(() -> {}); }

        /** @param settled called once, by whichever of {@link #begin} and {@link #giveUp} makes it final */
        HandOver(Runnable settled) { this.settled = settled; }

        /** On the supplier's thread: whether it may call the supplier, which it then must; false once given up on. */
        boolean begin() { return settle(BEGUN); }

        /**
         * On the caller's thread: whether it gave up on the call before it began, so it is never made; also how a
         * decide that never hands its action over (refused by the allowed-models file, no policy) makes it final.
         */
        boolean giveUp() { return settle(GIVEN_UP); }

        private boolean settle(int to) {
            if (!state.compareAndSet(WAITING, to)) return false;
            settled.run();
            return true;
        }

        /** Whether the supplier was, or is to be, called. */
        boolean began() { return state.get() == BEGUN; }
    }

    /** What every decision allowed is kept as. */
    private static final RuntimeException ALLOWED = new RuntimeException("allowed", null, false, false) {};

    /** A call for {@code caller}, as of now, with a new id. */
    Call call(Caller caller) { return new Call(this, caller, UUID.randomUUID().toString(), clock.instant()); }

    /** The call bound on this thread; null for none. */
    static Call current() { return CallScope.context() instanceof Call c ? c : null; }

    /**
     * Runs {@code work} as {@code caller}'s own call, which is recorded once it ends if it decided anything: the
     * server's own work, a plugin's start, or a video job's clip, made after its request ended. Without the gate, as
     * before: nothing bound. Each run is a call of its own, deciding afresh, so an {@code observe} its work needs
     * ({@link #observes}) is asked again, under {@code request}'s id where that is the id of a call that asked it
     * already (a clip's).
     */
    void runAs(Caller caller, String request, Runnable work) {
        if (!gates()) {
            work.run();
            return;
        }
        Call c = new Call(this, caller, request != null ? request : UUID.randomUUID().toString(), clock.instant());
        Event.Outcome outcome = Event.Outcome.FAILED;
        try {
            CallScope.run(c.bound(), work);
            outcome = Event.Outcome.COMPLETED;
        } finally {
            c.end();   // work it left running decides no more on it: one after its record would be in none
            // done, though the policy failed on something it went on without: failed (Call#undecided)
            if (outcome == Event.Outcome.COMPLETED && c.undecided()) outcome = Event.Outcome.FAILED;
            if (!c.actions.isEmpty())
                record(c, outcome == Event.Outcome.FAILED && c.refused ? Event.Outcome.REFUSED : outcome, 0);
        }
    }

    /** What tells whether a call's caller may know of a model, by its pool key ({@link #knowing}); null for none. */
    private volatile Predicate<String> knows;

    /**
     * Sets what tells whether the caller of the call bound on the thread may know of a model, by its pool key: the
     * decision a listing makes to list it, through the runtime's gate ({@link ProviderEngines#mayKnow}). The server sets
     * it with the gate, so that a call's errors name only models its caller may know of ({@link #knowing}).
     */
    void knows(Predicate<String> byPoolKey) { this.knows = byPoolKey; }

    /**
     * For the call bound on this thread, whether its caller may know of a model, by its pool key; null where nothing is
     * hidden from it: no call bound, no gate, or the server's own work ({@link #SERVER}), which is told to its log, and
     * so to whoever runs the server. For an error that names models besides the one asked for (a 409's holders,
     * {@link ApiError#insufficientMemory}): a model a listing leaves out for the caller is one it may not be told of
     * anywhere else either. Each answer is the gate's decision ({@link #check}), recorded as any other: the allowed-models file
     * checked every time, the policy's answer on the action kept for the call ({@code decided}), so a holder already
     * decided on in the call is answered from what was kept. A refusal, or a failure to decide (a 503), is a no, so a
     * policy that is down hides rather than tells. A refusal hides only its model, and the rest are decided on, to be
     * listed; after a failure the predicate decides on no more, and every model asked of it after is a no, so that a
     * policy that is down holds a 409 up once, not once for each holder. A refusal found so is no refusal of the
     * request, which asked for nothing it was refused: {@link #check} doesn't mark the call {@link Call#refused} for
     * it, the file's or the policy's ({@link #KNOWING}), so a 409 is recorded as failed, as it is without rules, while
     * a refusal on another thread of the same call meanwhile (a stream's model thread) still marks it.
     */
    static Predicate<String> knowing() {
        Call c = current();
        Predicate<String> knows = c == null ? null : c.access.knows;
        if (knows == null || c.caller == SERVER) return null;
        boolean[] failed = {false};
        return key -> {
            // once the policy has failed on one, decided on no more: each would wait as long, and be hidden alike
            if (failed[0]) return false;
            boolean before = KNOWING.get();
            KNOWING.set(true);
            try { return knows.test(key); }
            catch (RuntimeException e) {
                failed[0] = true;
                return false;
            } finally { KNOWING.set(before); }
        };
    }

    /**
     * Whether this thread is deciding whether a call's caller may know of a model ({@link #knowing}): a refusal then
     * hides the model, and is no refusal of the call. On the thread, not the call, so that another thread's refusal
     * on the same call is kept; the gate decides on this thread ({@link #check}), which marks a refusal where it gives
     * it, whether the file's, found every time, or the policy's, newly asked or kept: so a refusal kept from the 409's
     * own decision is one of the call when the request asks the same.
     */
    private static final ThreadLocal<Boolean> KNOWING = ThreadLocal.withInitial(() -> false);

    /** The models whose saved pin a request's load didn't apply, each logged once until one is applied again. */
    private final Set<String> pinsNotApplied = ConcurrentHashMap.newKeySet();

    /**
     * A request's pin of a model the server keeps pinned ({@link org.fornax4j.LocalRuntime#savedPins(
     * java.util.function.Predicate, java.util.function.ToIntFunction, java.util.function.BiPredicate)}): the server's
     * setting being carried out, not its caller's choice, so {@code decision} runs as {@link #SERVER}'s own work, with
     * the request's id ({@link #runAs}), and is decided and recorded as the server's. Whether the model is pinned: false
     * for a pin the rules refuse, logged (once until one of the model is applied again) and not applied, so the
     * request loads its model without pinning it rather than failing for it (one still pinned from before it failed keeps
     * that pin). A failure to decide (a 503) fails the request, as
     * ever; with no call bound, the decision is the unbound one ({@link #check}).
     */
    boolean savedPin(String model, Runnable decision) {
        Call c = current();
        if (c == null) {
            decision.run();
            return true;
        }
        try { runAs(SERVER, c.id, decision); }
        catch (org.fornax4j.GateRefusedException e) {
            ApiError a = refusal(e);
            if (a == null) throw e;
            if (pinsNotApplied.add(model))
                log.accept("the saved pin of " + model + " wasn't applied for request " + c.id + ", which loads it "
                        + "without pinning it: " + HostedPlugin.Log.oneLine(a.getMessage()));
            return false;
        }
        pinsNotApplied.remove(model);
        return true;
    }

    /**
     * The server's refusal that {@code e} is, a 403 its rules or its allowed-models file gave the runtime's gate ({@link #check}); else null, as for
     * a policy that failed (a 503) or any other failure.
     */
    static ApiError refusal(Throwable e) {
        return e instanceof org.fornax4j.GateRefusedException g && g.getCause() instanceof ApiError a && a.status == 403
                ? a : null;
    }

    // ---- caller ----

    /**
     * Who sent the request, by the plugin that identifies callers.
     *
     * @throws ApiError a 401 when it knows no one, its own 401 or 403 when it refuses, a 503 when it fails or is late
     */
    Caller identify(RequestHead head) {
        Caller c;
        try { c = call(identifier, () -> identifier.supplier().identify(head)); }
        catch (IdentificationRefusedException e) {
            ApiError refusal = new ApiError(e.status(), "invalid_request_error", e.getMessage(), null,
                    e.status() == 401 ? "unauthorized" : "forbidden");
            refusal.challenge = e.challenge();
            throw refusal;
        } catch (Exception e) {
            failed(identifier, "identifying a caller", e);
            throw unavailable("the server couldn't identify the request's caller just now");
        }
        if (c == null) throw new ApiError(401, "invalid_request_error", "the request's caller isn't one this server knows",
                null, "unauthorized");
        if (c.name().startsWith("(")) {   // the server's own names for its work and the plugins' ((server), ...)
            failed(identifier, "identifying a caller", new IllegalArgumentException("it named a caller " + c.name()
                    + ": a name in brackets is the server's own"));
            throw unavailable("the server couldn't identify the request's caller just now");
        }
        return c;
    }

    // ---- decision ----

    /**
     * The catalogue sets let through, by id: what decides on the optional groups run beside them
     * ({@link #besideADecidedModel}). Only sets the list has let through go in, so it holds at most the catalogue's.
     */
    private final Set<String> decidedSets = ConcurrentHashMap.newKeySet();

    /**
     * The runtime's gate: decides {@code kind} on {@code model} for the call bound on this thread, the allowed-models
     * file first ({@link #passesTheList}), every time, then the policy, once per call for each action ({@link Action}).
     * With no call bound, decided on by the file alone where there is no policy or recorder, as which models run
     * doesn't depend on who asks; else refused.
     *
     * @throws ApiError a 403 for a refusal, with the policy's reason or the file's; a 503 where the policy failed, or for
     *                  work bound to no call with a policy or a recorder
     */
    void check(Resolved model, Gate.Kind kind) {
        Call c = current();
        if (c == null && policy == null && recorder == null) {
            if (!passesTheList(model)) throw notListed();
            passed(model);
            return;
        }
        if (c == null) {
            String site = StackWalker.getInstance().walk(frames -> frames
                    .filter(f -> !f.getClassName().startsWith("org.fornax4j.LocalRuntime")
                            && !f.getClassName().equals(Access.class.getName()))
                    .findFirst().map(f -> f.getClassName() + "." + f.getMethodName() + ":" + f.getLineNumber()).orElse("?"));
            if (unbound.add(site)) log.accept("a model was asked for with no request or server call bound, at " + site
                    + ": refused (503)");
            throw unavailable("the server couldn't decide on the request just now");
        }
        String sha = policy != null || recorder != null ? mainSha256(model) : null;   // what they are given
        // the SHA-256 in it: a main file the Hub keeps in git has none until it is downloaded, so the policy is asked
        // again once it is on disk, as the runtime asks (Gate#check)
        Action action = new Action(kind.name().toLowerCase(Locale.ROOT),
                model.use().map(u -> u.name().toLowerCase(Locale.ROOT)).orElse(null), model.id(), sha, c.id);
        if (!passesTheList(model)) {
            // entered once, not asked: the same action may yet be asked of the policy by a spelling the file lists
            if (c.notListed.add(action)) {
                Decided d = c.enter(action);
                if (d == null) {
                    c.notListed.remove(action);
                    throw unavailable("the request has ended");
                }
                d.handOver.giveUp();
            }
            // a refusal of the call, but for one found asking whether the caller may know of a model (knowing)
            if (!KNOWING.get()) c.refused = true;
            throw notListed();
        }
        RuntimeException outcome = c.decided.computeIfAbsent(action, a -> ask(c, a));
        if (outcome != ALLOWED) {
            // a failure (503) is no refusal, nor one found asking whether the caller may know of a model (knowing)
            if (outcome instanceof ApiError e && e.status == 403 && !KNOWING.get()) c.refused = true;
            throw outcome;
        }
        passed(model);
    }

    /**
     * The policy's answer on {@code action}, which the allowed-models file has let through, for {@code c}: entered in
     * what it decided on, so a recorder with no policy still has it once in the record, as not asked. A failure (503)
     * is kept for the rest of the call as an answer is.
     */
    private RuntimeException ask(Call c, Action action) {
        // its record made already, as its request or its work ended (Call#end): nothing it decided now would be in it
        Decided decided = c.enter(action);
        if (decided == null) return unavailable("the request has ended");
        try {
            if (policy == null) return ALLOWED;
            Decision d;
            try { d = call(policy, decided.handOver, () -> policy.supplier().decide(c.caller, action), TIMEOUT); }
            catch (Exception e) {
                failed(policy, "deciding", e);
                return unavailable("the server couldn't decide on the request just now");
            }
            if (d == null) {
                failed(policy, "deciding", null);
                return unavailable("the server couldn't decide on the request just now");
            }
            return d.allowed() ? ALLOWED : new ApiError(403, "permission_error", d.reason(), null, "forbidden");
        } finally { decided.handOver.giveUp(); }   // never handed over (no policy): final, not asked
    }

    /**
     * {@code e} as {@code c}'s caller is told it: an {@code insufficient_memory} 409 without the server-wide totals
     * ({@link ApiError#withoutTotals}) for a caller that may not {@code observe} the server, asked only then; any
     * other error as it is.
     */
    ApiError toldTo(Call c, ApiError e) {
        return "insufficient_memory".equals(e.code) && !observes(c) ? ApiError.withoutTotals(e) : e;
    }

    /**
     * Whether the request bound on this thread may see what the server is doing now: asked of the policy as an
     * {@code observe} of {@code (server)}, once per call, decided and recorded as its other actions are
     * ({@link #ask}). {@code /health}, the estimate route and an {@code insufficient_memory}
     * 409 ({@link #toldTo}) answer with less for false, leaving out what tells of the server's other callers.
     *
     * <p>True without a policy: there is no one to ask, and a recorder alone doesn't turn each liveness probe of
     * {@code /health} into a record. The allowed-models file has no say, as it is about models. False for a refusal, and
     * also where the policy failed (a 503): the route answers its reduced view with a 200 rather than fail, so a liveness
     * check keeps being answered, for a policy that hangs after its time limit ({@link #TIMEOUT}, 5 s, longer than a 1 s
     * probe timeout such as Kubernetes' default), and its record says {@code FAILED}, as the failure is among the call's
     * answers ({@link Call#undecided}). With no call bound, false, as fails closed.
     */
    boolean observes() { return observes(current()); }

    /** {@link #observes()} for call {@code c}, bound on this thread or not; null for none. */
    boolean observes(Call c) {
        if (policy == null) return true;
        if (c == null) return false;
        // kept by its action, as the others are: one per call, whichever route asks
        RuntimeException outcome = c.decided.computeIfAbsent(new Action("observe", null, SERVER.name(), null, c.id),
                a -> ask(c, a));
        if (outcome == ALLOWED) return true;
        // a refusal is a view with less in it, not a refused call; a failure is kept, and its record reads it
        // (Call#undecided)
        return false;
    }

    /**
     * Whether the allowed-models file lets {@code model} through: listed ({@link #listed}), or files the runtime runs
     * beside a model let through ({@link #besideADecidedModel}); true without a file.
     */
    private boolean passesTheList(Resolved model) {
        return allowed == null || listed(model) || model.use().isEmpty() && besideADecidedModel(model);
    }

    /**
     * Notes {@code model}, let through, as a catalogue set whose optional groups may now run beside it: one with a use
     * passes the list only as listed.
     */
    private void passed(Resolved model) {
        if (allowed != null && model.use().isPresent() && ModelCatalog.byName(model.id()).isPresent())
            decidedSets.add(model.id());
    }

    private static ApiError notListed() {
        return new ApiError(403, "permission_error", "this model isn't one this server runs for its callers", null,
                "forbidden");
    }

    /** Whether the file lists {@code model}: by its id, the name it was asked by, or the SHA-256 of its main file. */
    private boolean listed(Resolved model) {
        if (allowed.contains(model.id()) || allowed.contains(model.name())) return true;
        String sha = allowed.stream().anyMatch(Access::sha256) ? mainSha256(model) : null;
        return sha != null && allowed.contains(sha);
    }

    /**
     * Whether {@code model}, resolved with no use, is files the runtime itself runs beside a model, picked by the
     * catalogue rather than named by a caller, so the file needn't list them: a catalogue set's optional group
     * ({@code <set>+<group>}: an image set's prompt upsampler), once the list has let its set through; or a set of a
     * kind that is only ever such files (a live transcription's VAD). A catalogue set with a use of its own, asked for
     * as such files, is decided on as the model it is; and a file a request names in place of a model's own (an
     * image's {@code text_encoder}) is decided on by its real path, so the file must list it, by real path or SHA-256.
     */
    private boolean besideADecidedModel(Resolved model) {
        String name = model.name();
        int plus = name.lastIndexOf('+');
        if (plus >= 0) {
            String set = name.substring(0, plus), group = name.substring(plus + 1);
            return decidedSets.contains(set)
                    && ModelCatalog.byName(set).flatMap(s -> s.optionalGroup(group)).isPresent();
        }
        return ModelCatalog.byName(name).filter(s -> s.kind() == ModelSet.Kind.VAD).isPresent();
    }

    /** The SHA-256 of the model's main file where it is on disk and known; else null. */
    private static String mainSha256(Resolved model) {
        try { return model.files().getFirst().sha256().orElse(null); }
        catch (RuntimeException e) { return null; }
    }

    private static ApiError unavailable(String message) { return new ApiError(503, "server_error", message, null, null); }

    // ---- record ----

    /**
     * Records what {@code c} did, as it ended with {@code outcome} and {@code status}: never on this thread. It ends
     * {@code c} first ({@link Call#end}), so the record holds every action it will ever decide on.
     */
    void record(Call c, Event.Outcome outcome, int status) {
        c.end();
        if (recorder == null) return;
        List<Decided> decided = List.copyOf(c.actions);
        Event event = new Event(c.caller, decided.stream().map(d -> d.action).toList(), outcome, status, c.started,
                clock.instant(), c.id, decided.stream().map(d -> d.handOver.began()).toList());
        try {
            records.execute(() -> {
                try { recorderReady.await(); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (!recorderStarted) {   // closed before its plugin started
                    log.accept("the server is stopping: plugin " + recorder.plugin() + " wasn't given the record of "
                            + "request " + c.id + ", as it hadn't started");
                    return;
                }
                long n = dropped.getAndSet(0);
                if (n > 0) {
                    try { call(recorder, () -> { recorder.supplier().dropped(n); return null; }); }
                    catch (Exception e) { log.accept("plugin " + recorder.plugin() + " failed taking the count of " + n
                            + " records dropped: " + why(e)); }
                }
                try {
                    call(recorder, () -> { recorder.supplier().record(event); return null; });
                    if (recordsFailing.compareAndSet(true, false)) log.accept("plugin " + recorder.plugin() + " records again");
                } catch (Exception e) {
                    if (recordsFailing.compareAndSet(false, true))
                        log.accept("plugin " + recorder.plugin() + " failed recording a request: " + why(e));
                }
            });
        } catch (RejectedExecutionException e) {
            if (records.isShutdown()) {   // stopping: past close, each logged here
                log.accept("the server is stopping: plugin " + recorder.plugin() + " wasn't given the record of request "
                        + c.id);
                return;
            }
            if (dropped.getAndIncrement() == 0)
                log.accept("records are coming faster than plugin " + recorder.plugin() + " takes them: "
                        + RECORD_QUEUE + " waiting; those past it are dropped and counted");
        }
    }

    // ---- calls to suppliers ----

    /**
     * {@code c}, on a thread of its own with its plugin's class loader, within the time limit.
     *
     * @throws TimeoutException past it (the call interrupted), and whatever {@code c} throws
     */
    private <T> T call(Supplied<?> s, Callable<T> c) throws Exception { return call(s, new HandOver(), c, TIMEOUT); }

    /**
     * {@link #call(Supplied, Callable)} through {@code handOver}, within {@code timeLimit}: once this returns or throws,
     * {@code handOver} is final, {@link HandOver#began began} if and only if {@code c} runs.
     */
    <T> T call(Supplied<?> s, HandOver handOver, Callable<T> c, Duration timeLimit) throws Exception {
        if (!s.inFlight().tryAcquire())
            throw new IllegalStateException(MAX_IN_FLIGHT + " calls to it are still running, past their time limit");
        // taken by the call as it begins, which then releases its place as it ends, however late; or by its caller,
        // past the time limit, for a call that never began: so a call still running past its limit keeps its place
        Future<T> f;
        try {
            f = calls.submit(() -> {
                if (!handOver.begin()) return null;   // given up on before it began: not run
                try {
                    Thread.currentThread().setContextClassLoader(s.loader());
                    return c.call();
                } finally { s.inFlight().release(); }
            });
        } catch (RejectedExecutionException e) {
            handOver.giveUp();
            s.inFlight().release();
            throw new IllegalStateException("the server is closing", e);
        }
        try { return f.get(timeLimit.toNanos(), TimeUnit.NANOSECONDS); }
        catch (TimeoutException | InterruptedException e) {
            f.cancel(true);
            if (handOver.giveUp()) s.inFlight().release();   // it never began, and now never will
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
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

    /** Stops calling the suppliers; the records still queued written first, within the time limit. */
    @Override public void close() {
        if (records != null) {
            recorderReady.countDown();   // a recorder's plugin that never started: what waits is logged, not given
            records.shutdown();
            try { records.awaitTermination(TIMEOUT.toNanos(), TimeUnit.NANOSECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            long n = dropped.getAndSet(0) + records.getQueue().size();
            if (n > 0) log.accept("the server is stopping: plugin " + recorder.plugin() + " wasn't given " + n + " records");
        }
        if (calls != null) calls.shutdownNow();
    }
}
