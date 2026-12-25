package org.fornax4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * A child JVM that hosts engine instances ({@link WorkerService}s) so that a native crash in one of them (an abort, a
 * segfault, a failed {@code GGML_ASSERT}) kills only the worker. The calls in flight then fail with a
 * {@link WorkerCrashedException}; the next call starts a new worker and loads its models again. You mostly use one
 * through an engine's isolated model ({@code LlamaModel.isolated(...)}), which owns a worker of its own.
 *
 * <ul>
 *   <li><b>Process.</b> {@code java} from this JVM's {@code java.home}, with the same class path, every {@code -Dfornax.*}
 *   property, and {@code --enable-native-access=ALL-UNNAMED}: it finds the same natives this JVM would. It starts on first
 *   use. A {@link Launcher} may start it instead (a sandbox that confines itself, then runs that same command in its
 *   own place).</li>
 *   <li><b>Environment.</b> Only what a worker needs: the system's own variables, and the GPU drivers', the engines' and
 *   Fornax's settings. Not the rest of this JVM's, where an app keeps its tokens, keys and passwords. Pass a service what
 *   else it needs with {@link Options#withEnvironment}.</li>
 *   <li><b>No core files.</b> On Linux and macOS a worker turns its core dumps off as it starts: a core holds the prompts
 *   and the model.</li>
 *   <li><b>Transport.</b> A Unix domain socket in a private temporary directory, for calls, results, cancels and each
 *   streamed item: the worker connects to it, or, with a {@link Launcher} that {@linkplain Launcher#passesChannel()
 *   passes the channel}, is handed the connection already made, as its standard input. Payloads over
 *   {@link Options#sharedMemoryThreshold} (images, audio) go through a memory-mapped file on {@code /dev/shm} instead.</li>
 *   <li><b>Bounds.</b> This JVM bounds what it accepts from a worker: a payload up to {@link Options#maxPayload}, checked
 *   before anything is mapped or copied; a call's events waiting for its caller up to {@link Options#eventBacklog}; an
 *   error's causes, stack and message cut to a fixed size; and an exception rebuilt as its own class only for those
 *   listed ({@link #rebuilds}), any other arriving as a {@link WorkerException}. A call past the first two fails alone;
 *   a frame that names another instance than its call's is dropped; a worker that sends what can't be read at all is
 *   ended, as a crash. Each line of its output is kept to its first 8 KiB.</li>
 *   <li><b>Health.</b> A ping every {@link Options#heartbeat}; a worker that answers nothing for
 *   {@link Options#heartbeatTimeout} is killed, and counts as crashed. {@link #ping()} measures a round trip.</li>
 *   <li><b>Restart.</b> After a crash the next call starts a new worker, waiting first for a backoff that doubles with
 *   each crash in a row (from {@link Options#backoff} to {@link Options#maxBackoff}) and resets after a call succeeds.
 *   A model that crashes the worker as it loads can't make it spin.</li>
 *   <li><b>A failed model.</b> One whose computation failed part-way ({@link ModelFailedException}) can't be used again;
 *   when its device was lost, no model can load on that device in the worker's process, and should its close keep its
 *   memory, only the end of that process gives it back. A new process is the one remedy for all three, and it counts as
 *   a crash: the next call to any of the worker's models loads it in a new one. The failed call, or the load, says so. A
 *   lost device is said to be the worker's, not with the backend's words to restart the application, which would make a
 *   {@link ModelPool} here load nothing more: those are the exception's cause. When nothing else runs in the worker
 *   (another model's call, load or close), it is ended before the failed call returns. Otherwise it is retired: nothing
 *   new is sent to it, not even the failed model's next call, which goes with every other to a new process (no call is
 *   refused), and it is ended, on a thread of its own, once those other calls have returned; the failed model's own
 *   calls still in it fail with it. Models whose calls never stop for long can't keep a failed one out of use. Until it
 *   ends it holds what it held, beside the new one.</li>
 *   <li><b>Reaping.</b> The worker exits when its standard input or its socket closes: when this JVM closes it, or
 *   dies. (With a channel passed as its standard input, they are one.)</li>
 * </ul>
 */
public final class Worker implements AutoCloseable {
    /**
     * How a worker is launched and watched, and how much this JVM accepts from it.
     * @param jvmArgs               more JVM options for the worker ({@code -Xmx2g}, ...), after Fornax's own
     * @param classPath             the worker's class path: this JVM's {@code java.class.path} by default. Its fornax-core
     *                              must be this JVM's version: a worker of another version may not be understood, and
     *                              its answers may be dropped
     * @param heartbeat             how often to ping the worker: longer than 0, and shorter than heartbeatTimeout
     * @param heartbeatTimeout      how long the worker may stay silent before it is killed, not counting its start
     *                              (startTimeout has that). Pings don't wait for this JVM's copies of the calls it
     *                              sends. One too long to count in nanoseconds (some 292 years) is taken as never
     * @param startTimeout          how long the worker has to start and connect
     * @param sharedMemoryThreshold payloads bigger than this many bytes go through shared memory
     * @param backoff               the wait before the first restart after a crash; it doubles with each crash in a row
     * @param maxBackoff            the longest wait before a restart
     * @param echoOutput            copy the worker's output (the engines' logs) to this JVM's standard error
     * @param environment           environment variables for the worker, beside those it is passed anyway (or in their place).
     *                              Not shown by {@link #toString}. The way to pass a secret: every {@code -Dfornax.*} property
     *                              of this JVM, and jvmArgs, are on the worker's command line, which other users can see
     * @param maxPayload            the most bytes this JVM takes in one payload from the worker (a result, an event, an
     *                              error), whether it comes in its frame or through shared memory: 1 GiB by default. It is
     *                              checked against the size the frame states and, for a payload in a file of its own, the
     *                              file's size, before anything is mapped or copied. A bigger one fails its call with an
     *                              {@link IllegalStateException} that says so, and the call is cancelled in the worker; the
     *                              worker and its other calls go on. A frame over the socket is never more than 64 MiB,
     *                              whatever this is: a bigger payload comes through shared memory
     * @param eventBacklog          the most bytes of a call's events that wait here for its caller to take them, each
     *                              counted with 128 bytes more for what holds it: 256 MiB by default. A caller
     *                              that falls further behind has its call fail with a {@link StreamOverflowException}, and
     *                              the call is cancelled in the worker; what waited is dropped at once. One event always
     *                              fits, however big, when none waits. The worker's other calls, and its pings, never wait
     *                              for a slow caller
     * @param environmentEdit       what makes each start's environment its own, given it after the variables every
     *                              worker is passed and before {@code environment}: it may remove variables as well as
     *                              set them, as {@code environment} can't. How a runtime gives the workers its loads
     *                              start its own environment ({@code LocalRuntime.workerEnvironment}, #1273): the shared
     *                              server's model cache and folders, say, in place of its caller's. Each restart after a
     *                              crash is given the same. Null, the default, for none
     */
    public record Options(List<String> jvmArgs, String classPath, Duration heartbeat, Duration heartbeatTimeout,
                          Duration startTimeout, int sharedMemoryThreshold, Duration backoff, Duration maxBackoff,
                          boolean echoOutput, Map<String, String> environment, int maxPayload, long eventBacklog,
                          Consumer<Map<String, String>> environmentEdit) {
        /** {@link #maxPayload}'s default: 1 GiB, more than any engine's result or event. */
        public static final int DEFAULT_MAX_PAYLOAD = 1 << 30;
        /** {@link #eventBacklog}'s default: 256 MiB. */
        public static final long DEFAULT_EVENT_BACKLOG = 256L << 20;

        public static final Options DEFAULT = new Options(List.of(), null, Duration.ofSeconds(2), Duration.ofSeconds(30),
                Duration.ofSeconds(60), 64 << 10, Duration.ofMillis(250), Duration.ofSeconds(30), true, Map.of(),
                DEFAULT_MAX_PAYLOAD, DEFAULT_EVENT_BACKLOG, null);

        public Options {
            jvmArgs = List.copyOf(jvmArgs);
            environment = Map.copyOf(environment);
            environment.forEach((n, v) -> {
                if (n.isEmpty() || n.indexOf('=') >= 0 || n.indexOf('\0') >= 0)
                    throw new IllegalArgumentException("not a name for an environment variable: " + n.replace('\0', '?'));
                if (v.indexOf('\0') >= 0) throw new IllegalArgumentException("the environment variable " + n + " has a NUL character in its value");
            });
            Objects.requireNonNull(heartbeat);
            Objects.requireNonNull(heartbeatTimeout);
            Objects.requireNonNull(startTimeout);
            Objects.requireNonNull(backoff);
            Objects.requireNonNull(maxBackoff);
            if (sharedMemoryThreshold < 0) throw new IllegalArgumentException("sharedMemoryThreshold must be at least 0");
            if (!heartbeat.isPositive() || !heartbeatTimeout.isPositive())
                throw new IllegalArgumentException("the heartbeat and its timeout must be longer than 0");
            if (heartbeat.compareTo(heartbeatTimeout) >= 0)
                throw new IllegalArgumentException("the heartbeat (" + heartbeat + ") must be shorter than its timeout (" + heartbeatTimeout + ")");
            if (maxPayload < 1) throw new IllegalArgumentException("maxPayload must be at least 1 byte");
            if (eventBacklog < 1) throw new IllegalArgumentException("eventBacklog must be at least 1 byte");
        }

        public Options withJvmArgs(String... args) { return new Options(List.of(args), classPath, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echoOutput, environment, maxPayload, eventBacklog, environmentEdit); }
        public Options withClassPath(String cp) { return new Options(jvmArgs, cp, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echoOutput, environment, maxPayload, eventBacklog, environmentEdit); }
        public Options withHeartbeat(Duration every, Duration timeout) { return new Options(jvmArgs, classPath, every, timeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echoOutput, environment, maxPayload, eventBacklog, environmentEdit); }
        public Options withSharedMemoryThreshold(int bytes) { return new Options(jvmArgs, classPath, heartbeat, heartbeatTimeout, startTimeout, bytes, backoff, maxBackoff, echoOutput, environment, maxPayload, eventBacklog, environmentEdit); }
        public Options withBackoff(Duration first, Duration max) { return new Options(jvmArgs, classPath, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, first, max, echoOutput, environment, maxPayload, eventBacklog, environmentEdit); }
        public Options withEchoOutput(boolean echo) { return new Options(jvmArgs, classPath, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echo, environment, maxPayload, eventBacklog, environmentEdit); }
        public Options withEnvironment(Map<String, String> variables) { return new Options(jvmArgs, classPath, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echoOutput, variables, maxPayload, eventBacklog, environmentEdit); }
        /** With {@link #maxPayload} of {@code bytes}. */
        public Options withMaxPayload(int bytes) { return new Options(jvmArgs, classPath, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echoOutput, environment, bytes, eventBacklog, environmentEdit); }
        /** With {@link #eventBacklog} of {@code bytes}. */
        public Options withEventBacklog(long bytes) { return new Options(jvmArgs, classPath, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echoOutput, environment, maxPayload, bytes, environmentEdit); }

        /**
         * With {@link #environmentEdit} {@code edit}, in place of any it had: null for none. A runtime's loads start
         * their workers with its own ({@code LocalRuntime.workerEnvironment}, #1273).
         */
        public Options withEnvironmentEdit(Consumer<Map<String, String>> edit) { return new Options(jvmArgs, classPath, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echoOutput, environment, maxPayload, eventBacklog, edit); }

        /** With no {@link #environmentEdit}: as before it was one of the options. */
        public Options(List<String> jvmArgs, String classPath, Duration heartbeat, Duration heartbeatTimeout, Duration startTimeout,
                       int sharedMemoryThreshold, Duration backoff, Duration maxBackoff, boolean echoOutput, Map<String, String> environment,
                       int maxPayload, long eventBacklog) {
            this(jvmArgs, classPath, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echoOutput, environment,
                    maxPayload, eventBacklog, null);
        }

        /** With the default {@link #maxPayload} and {@link #eventBacklog}. */
        public Options(List<String> jvmArgs, String classPath, Duration heartbeat, Duration heartbeatTimeout, Duration startTimeout,
                       int sharedMemoryThreshold, Duration backoff, Duration maxBackoff, boolean echoOutput, Map<String, String> environment) {
            this(jvmArgs, classPath, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echoOutput, environment,
                    DEFAULT_MAX_PAYLOAD, DEFAULT_EVENT_BACKLOG);
        }

        /** With no environment variables of its own, and the default {@link #maxPayload} and {@link #eventBacklog}. */
        public Options(List<String> jvmArgs, String classPath, Duration heartbeat, Duration heartbeatTimeout, Duration startTimeout,
                       int sharedMemoryThreshold, Duration backoff, Duration maxBackoff, boolean echoOutput) {
            this(jvmArgs, classPath, heartbeat, heartbeatTimeout, startTimeout, sharedMemoryThreshold, backoff, maxBackoff, echoOutput, Map.of());
        }

        /** The environment's names only: its values may be secrets. */
        @Override public String toString() {
            return "Options[jvmArgs=" + jvmArgs + ", classPath=" + classPath + ", heartbeat=" + heartbeat + ", heartbeatTimeout=" + heartbeatTimeout
                    + ", startTimeout=" + startTimeout + ", sharedMemoryThreshold=" + sharedMemoryThreshold + ", backoff=" + backoff
                    + ", maxBackoff=" + maxBackoff + ", echoOutput=" + echoOutput + ", environment=" + environment.keySet()
                    + ", maxPayload=" + maxPayload + ", eventBacklog=" + eventBacklog
                    + (environmentEdit != null ? ", environmentEdit" : "") + "]";
        }
    }

    /**
     * Has an exception of {@code type} that a worker's service throws arrive in this JVM as that type, made by
     * {@code make} from the worker's message (with the worker's stack trace and causes). The JDK's common unchecked
     * exceptions ({@link IllegalArgumentException}, {@link IllegalStateException},
     * {@link java.util.concurrent.CancellationException}, ...) and Fornax's own are rebuilt already; an engine module
     * adds its own here, before its first call. Any other arrives as a {@link WorkerException} naming its class: no
     * class is looked up or loaded by a name a worker sends.
     */
    public static <T extends RuntimeException> void rebuilds(Class<T> type, java.util.function.Function<String, ? extends T> make) {
        Frames.rebuilds(Objects.requireNonNull(type), Objects.requireNonNull(make));
    }

    private static final int TAIL_LINES = 40;
    /** The most characters kept of a line of the worker's output: the rest of a longer one is dropped, and it says so. */
    static final int MAX_LINE = 8 << 10;
    /** The most characters kept of the worker's last lines of output, all told (each cut to {@link #MAX_LINE} bytes). */
    static final int TAIL_CHARS = 64 << 10;

    /**
     * Reads lines from {@code in} until it ends, handing each to {@code each} without its line break ({@code \n},
     * {@code \r} or both): as a readLine would, but keeping no more than {@code max} bytes of a line, the rest of a longer one dropped as it comes and the
     * line marked {@link Frames#CUT}. What follows a line's end is read as the next line, however long the last was.
     */
    static void readLines(InputStream in, int max, Consumer<String> each) throws IOException {
        byte[] buf = new byte[8192], line = new byte[max];
        int len = 0;
        boolean cut = false, afterCr = false;   // afterCr: a \n next ends no line, the \r before it did
        for (int n; (n = in.read(buf)) >= 0; ) {
            for (int i = 0; i < n; i++) {
                byte b = buf[i];
                if (b == '\n' && afterCr) {
                    afterCr = false;
                } else if (b == '\n' || b == '\r') {
                    each.accept(line(line, len, cut));
                    len = 0;
                    cut = false;
                    afterCr = b == '\r';
                } else {
                    afterCr = false;
                    if (len < max) line[len++] = b;
                    else cut = true;
                }
            }
        }
        if (len > 0 || cut) each.accept(line(line, len, cut));
    }

    private static String line(byte[] bytes, int len, boolean cut) {
        String s = new String(bytes, 0, len, StandardCharsets.UTF_8);
        return cut ? s + Frames.CUT : s;
    }
    private static final ScheduledExecutorService HEARTBEATS = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "fornax-worker-heartbeat");
        t.setDaemon(true);
        return t;
    });

    /**
     * A program that starts the worker's JVM in its own place: a sandbox that confines itself, then runs the JVM. The
     * worker's command becomes {@link #prefix} followed by the {@code java} command it would run otherwise. The program
     * must run that command with {@code execve} (the same process: the worker's pid, pipes and environment), and change
     * nothing it is given: it is started as the JVM would be, with the trimmed environment ({@link WorkerEnvironment})
     * and {@link Options#environment}, and its standard input, output and error are the worker's. So everything a worker
     * is promised still holds: it is killed, watched and reaped by that pid, and given only that environment.
     *
     * <p>A launcher is the application's own code, trusted as such: what it returns is run as given, so it decides
     * what runs as the worker. Fornax checks nothing of it; never build a prefix from input the application doesn't
     * trust.
     */
    @FunctionalInterface
    public interface Launcher {
        /**
         * The program and its arguments, put before the {@code java} command, for a worker about to start. Called on each
         * start, after its folders are made and before the process starts; a throw fails that start (the folders are
         * removed). It may refuse the folders it is given.
         * @param socket          the Unix domain socket the worker connects to, or the launcher does where it
         *                        {@linkplain #passesChannel() passes the channel} (its folder is private to this user)
         * @param sharedDirectory the folder the worker and this JVM pass big payloads through: made for this start,
         *                        private to this user (mode 0700 on POSIX), and deleted when the worker ends
         */
        List<String> prefix(Path socket, Path sharedDirectory);

        /**
         * Whether this launcher hands the worker its channel to this JVM, rather than have the worker connect: it connects
         * to {@code socket} itself, before it runs the JVM (before it confines itself, say), and makes the connection the
         * JVM's standard input (file descriptor 0), which the worker takes as its channel
         * ({@link System#inheritedChannel()}). So the worker never makes or connects a socket of its own, and a launcher
         * may deny it that altogether. The worker then goes when that channel ends (it is its standard input too), and
         * its start is timed from the connection to its first answer, by {@link Options#startTimeout}. Payloads still go
         * through the shared-memory folder. False by default: the worker connects to the socket by its path.
         */
        default boolean passesChannel() { return false; }
    }

    private final String name;
    private final Options options;
    private final Launcher launcher;   // null: java itself
    private final ReentrantLock lock = new ReentrantLock();
    private final java.util.concurrent.locks.Condition changed = lock.newCondition();
    private final AtomicLong ids = new AtomicLong();
    private final Map<Long, Instance> instances = new ConcurrentHashMap<>();
    volatile Consumer<byte[]> beforeCopy = payload -> {};   // for tests: a copy that takes long, on the sender's thread
    volatile Consumer<Byte> written = type -> {};           // for tests: each frame's type, as it is written
    volatile Runnable afterShared = () -> {};               // for tests: a big payload is in shared memory, its frame not yet made
    volatile Runnable afterConnect = () -> {};               // for tests: a start that takes long, or fails once connected
    volatile Consumer<Path> madeFolder = folder -> {};      // for tests: each temporary folder a start makes, as it is made
    private Incarnation current;          // guarded by lock: the one new calls go to
    private final List<Incarnation> retiring = new ArrayList<>();   // guarded by lock: ones a model failed in, ended once their other calls return
    private int generation;               // guarded by lock: the number of workers started
    private int crashesInARow;            // guarded by lock
    private long lastCrashNanos;          // guarded by lock
    private Process undead;               // guarded by lock: one that was killed and didn't end, as one stuck in a driver may not
    private boolean closed;               // guarded by lock

    /** What a model whose worker lost its device fails with: never the backend's "restart the application", as the worker restarts itself. */
    static final String DEVICE_LOST = "the GPU device was lost in this model's worker; the next call loads it in a new one";

    /** Run between what must be one step to callers and what could come between: "found" a worker to call, "ending" one. For tests. */
    volatile Consumer<String> at = where -> {};

    public Worker() { this("worker", Options.DEFAULT); }

    /** @param name for the worker's threads and messages (an engine passes its model file's name) */
    public Worker(String name, Options options) { this(name, options, null); }

    /**
     * A worker whose JVM {@code launcher} starts (a sandbox, say): see {@link Launcher}.
     * @param name for the worker's threads and messages
     */
    public Worker(String name, Options options, Launcher launcher) {
        this.name = Objects.requireNonNull(name);
        this.options = Objects.requireNonNull(options);
        this.launcher = launcher;
    }

    /**
     * Creates a service in the worker (starting the worker if it isn't running) and returns a handle to it. The
     * worker builds it with {@code new serviceClass(config)}; after a crash, the next call builds it again in the new
     * worker from the same config.
     * @throws WorkerCrashedException if the worker died while creating it (a model that crashes its engine as it loads)
     */
    public Instance open(String serviceClass, byte[] config) { return open(serviceClass, config, 1); }

    /**
     * {@link #open(String, byte[])} for a service that runs up to {@code lanes} calls at once (its
     * {@link WorkerService#lanes()}: a language model with slots), so that many of {@link Instance#invoke} run
     * together instead of one after another.
     */
    public Instance open(String serviceClass, byte[] config, int lanes) {
        if (lanes < 1) throw new IllegalArgumentException("lanes must be at least 1");
        Instance i = new Instance(ids.incrementAndGet(), serviceClass, config == null ? new byte[0] : config, lanes);
        instances.put(i.id, i);
        try {
            i.ensureOpen();
        } catch (RuntimeException | Error e) {
            instances.remove(i.id);
            throw e;
        } finally { endIfIdle(); }
        return i;
    }

    /** The round trip of a ping to the worker, starting it if it isn't running: a health check. */
    public Duration ping() {
        Incarnation inc = running();
        long id = ids.incrementAndGet();
        Pending p = inc.register(id, 0);
        long start = System.nanoTime();
        try {
            inc.send(Frames.PING, id, 0, null, null);
            p.await(null, null, inc);
            return Duration.ofNanos(System.nanoTime() - start);
        } finally {
            inc.pending.remove(id);
        }
    }

    /** Whether a worker process is running now that new calls go to: not one that is retired, as a model failed in it. */
    public boolean isRunning() {
        lock.lock();
        try { return current != null && !current.dead; } finally { lock.unlock(); }
    }

    /** The process id of the running worker that new calls go to, or -1. */
    public long pid() {
        lock.lock();
        try { return current != null && !current.dead ? current.process.pid() : -1; } finally { lock.unlock(); }
    }

    /** How many worker processes have been started, counting the first: one more than the restarts. */
    public int starts() {
        lock.lock();
        try { return generation; } finally { lock.unlock(); }
    }

    /**
     * Kills the running worker process, if there is one, as a crash would end it: the calls in flight in it fail with a
     * {@link WorkerCrashedException}, and the next call starts a new process (after the backoff). Through the process
     * itself, never by its pid: a process that has already ended, whose pid may since be another's, is never signalled.
     * For a caller's own deadline on its calls. Safe from any thread, beside calls and {@link #close}; it does nothing
     * when no worker process runs (none started yet, or the worker closed); one being started is killed once it has.
     */
    public void kill() {
        Incarnation inc;
        lock.lock();
        try { inc = current != null && !current.dead ? current : null; } finally { lock.unlock(); }
        if (inc != null) inc.process.destroyForcibly();
    }

    /** The running worker's shared-memory directory, or null: for tests. */
    Path sharedDir() {
        lock.lock();
        try { return current != null && !current.dead ? current.sharedDir : null; } finally { lock.unlock(); }
    }

    /** The wait before the next restart, measured from the last crash; zero when the last call succeeded: for tests. */
    Duration nextBackoff() {
        lock.lock();
        try { return crashesInARow == 0 ? Duration.ZERO : Duration.ofNanos(backoffNanos()); } finally { lock.unlock(); }
    }

    /** Whether {@link #close()} has been called. */
    public boolean isClosed() {
        lock.lock();
        try { return closed; } finally { lock.unlock(); }
    }

    /**
     * Stops the worker, and any retired one that hasn't ended yet: its models are freed with the process, and calls in
     * flight fail with an {@link IllegalStateException}. Idempotent.
     */
    @Override public void close() {
        List<Incarnation> going = new ArrayList<>();
        lock.lock();
        try {
            closed = true;
            if (current != null) going.add(current);
            going.addAll(retiring);
            current = null;
            retiring.clear();
            changed.signalAll();
        } finally { lock.unlock(); }
        RuntimeException failure = null;
        for (Incarnation inc : going) {
            try { inc.stop(); }
            catch (RuntimeException e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
        }
        if (failure != null) throw failure;
    }

    // ---- one worker process ----

    /** The running worker, starting one (after the backoff, if the last one crashed) if there is none. */
    private Incarnation running() {
        lock.lock();
        try {
            while (true) {
                if (closed) throw new IllegalStateException("worker " + name + " is closed");
                if (current != null && !current.dead) {
                    if (!current.ending) return current;
                    changed.await();   // it has been killed, and died() says when it has gone
                    continue;
                }
                if (undead != null && undead.isAlive())
                    throw new ModelFailedException("a computation failed in worker " + name + ", and its process (pid " + undead.pid()
                            + ") has been killed but has not ended: it still holds its memory, so no other is started");
                long wait = crashesInARow == 0 ? 0 : backoffNanos() - (System.nanoTime() - lastCrashNanos);
                if (wait <= 0) break;
                changed.awaitNanos(wait);
            }
            generation++;
            try {
                current = onItsOwnThread(() -> new Incarnation(generation));
            } catch (WorkerCrashedException e) {
                crashed();
                throw e;
            }
            return current;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting to restart worker " + name, e);
        } finally { lock.unlock(); }
    }

    private long backoffNanos() {
        long first = options.backoff.toNanos(), max = options.maxBackoff.toNanos();
        int doublings = Math.min(crashesInARow - 1, 30);
        return Math.min(max, first << doublings < 0 ? max : first << doublings);
    }

    /**
     * Notes that the model of instance failed in inc. If nothing else runs there, inc is to be ended at once (by
     * {@link #endIfIdle}), and calls wait for that ({@link #running}); otherwise it is retired: the next call starts a new
     * worker, and inc is ended when the last of its other calls returns. Under the lock that a call, a load or a free
     * starts in a worker under ({@link Incarnation#admits}), so none is cut off, and none is sent to it after.
     */
    private void modelFailedIn(Incarnation inc, long instance) {
        lock.lock();
        try {
            inc.modelFailed = true;
            inc.failedModels.add(instance);
            if (inc != current || inc.ending) return;   // gone, closed, retired, or being ended already
            if (idle(inc)) {
                inc.ending = true;   // by endIfIdle, before the failed call returns
                return;
            }
            inc.retired = true;
            current = null;
            retiring.add(inc);
            crashed();   // as an end would be: a model that fails as it loads can't make new workers spin
            changed.signalAll();
        } finally { lock.unlock(); }
    }

    /**
     * Ends a worker that a model failed in once nothing else runs in it: the current one, which calls are waiting for, on
     * this thread, returning once it has gone; a retired one on a thread of its own, as nothing waits for it. Called after
     * every call, load and close, with none of their locks held, so that whichever is the last sees it.
     */
    private void endIfIdle() {
        Incarnation now = null;
        List<Incarnation> retired = new ArrayList<>();
        lock.lock();
        try {
            if (current != null && current.ending && !current.dead && !current.stopping) now = current;
            for (Incarnation inc : retiring) {
                if (inc.ending || inc.dead || inc.stopping || !idle(inc)) continue;
                inc.ending = true;
                retired.add(inc);
            }
        } finally { lock.unlock(); }
        for (Incarnation inc : retired) {
            at.accept("ending");
            try { Thread.ofPlatform().name("fornax-worker-end-" + name).daemon(true).start(inc::endFailed); }
            catch (RuntimeException | Error noThread) { inc.endFailed(); }   // no memory for a thread: here, then
        }
        if (now != null) {
            at.accept("ending");
            now.endFailed();
        }
    }

    /**
     * Caller holds lock. Whether no call runs in inc, and no model loads or is freed there, but those of a model that
     * failed in it: all its calls there fail. Not whether a model is opening: that may be a load waiting for a worker.
     */
    private boolean idle(Incarnation inc) {
        for (Instance i : instances.values()) {
            if (inc.failedModels.contains(i.id)) continue;
            if (i.busyIn == inc || i.inFlight.containsValue(inc)) return false;
        }
        return true;
    }

    /** Caller holds lock. */
    private void crashed() {
        crashesInARow++;
        lastCrashNanos = System.nanoTime();
    }

    private void succeeded() {
        lock.lock();
        try { crashesInARow = 0; } finally { lock.unlock(); }
    }

    /** In the temporary directory, which others may write to: so under a name they can't have put a link at first. */
    static Path errorFile() {
        return Path.of(System.getProperty("java.io.tmpdir"), "fornax-worker-" + java.util.UUID.randomUUID() + "-hs_err_pid%p.log");
    }

    /** A duration in units of a long, or Long.MAX_VALUE for one too long for them. */
    private static long saturated(java.util.function.LongSupplier units) {
        try { return units.getAsLong(); }
        catch (ArithmeticException tooLong) { return Long.MAX_VALUE; }
    }

    private final class Incarnation {
        final int gen;
        final Process process;
        final SocketChannel channel;
        final Path dir, sharedDir;
        final Frames.Writer writer;
        final Map<Long, Pending> pending = new ConcurrentHashMap<>();
        final ArrayDeque<String> tail = new ArrayDeque<>();     // guarded by itself
        private long tailChars;                                 // the characters in tail; guarded by it
        final CountDownLatch gone = new CountDownLatch(1);
        final Thread pump;
        final LinkedBlockingDeque<Outgoing> outbox = new LinkedBlockingDeque<>();
        final AtomicBoolean pingWaits = new AtomicBoolean();
        final ScheduledFuture<?> heartbeat;
        final Silence silence = new Silence(System::nanoTime);
        /** Its channel was passed to it by the launcher: connected before the JVM starts, so started once it first answers. */
        final boolean passed = launcher != null && launcher.passesChannel();
        final long startedNanos = System.nanoTime();
        volatile boolean answered, startTimedOut;
        /** The heartbeat's timeout: one too long for nanoseconds (some 292 years) is as long as there are. */
        private final long timeoutNanos = saturated(options.heartbeatTimeout::toNanos);
        volatile boolean dead, stopping, unresponsive, modelFailed, ending, retired;
        final java.util.Set<Long> failedModels = ConcurrentHashMap.newKeySet();   // the instances whose model failed in it
        volatile RuntimeException death;
        /** What it sent that broke the protocol, which this JVM ended it for. */
        volatile Frames.Malformed malformed;

        /** Caller holds lock. Whether a call, a load or a free may start in it: it is neither being ended nor retired. */
        boolean admits() { return !ending && !retired; }

        Incarnation(int gen) {
            this.gen = gen;
            Path dir = null, shared = null;
            Process p = null;
            try {
                dir = made(Files.createTempDirectory("fornax-worker-"));  // owner-only on POSIX file systems
                Path dev = Path.of("/dev/shm");
                shared = Files.isDirectory(dev) && Files.isWritable(dev) ? made(Files.createTempDirectory(dev, "fornax-worker-")) : dir;
                Path sock = dir.resolve("s");
                if (sock.toString().length() > 100) {  // sun_path is 104 to 108 bytes
                    if (shared != dir) deleteQuietly(dir);
                    dir = made(Files.createTempDirectory(Path.of("/tmp"), "fornax-worker-"));
                    sock = dir.resolve("s");
                }
                try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                    server.bind(UnixDomainSocketAddress.of(sock));
                    ProcessBuilder b = new ProcessBuilder(command(sock, shared)).redirectErrorStream(true);
                    b.environment().keySet().removeIf(v -> !WorkerEnvironment.passes(v));
                    // a runtime's: the shared server's model cache and folders (#1273); each restart the same
                    if (options.environmentEdit != null) options.environmentEdit.accept(b.environment());
                    b.environment().putAll(options.environment);
                    WorkerEnvironment.warn(System.getenv().keySet(), options.environment.keySet());
                    p = b.start();
                    this.process = p;
                    this.dir = dir;
                    this.sharedDir = shared;
                    this.pump = Thread.ofPlatform().name("fornax-worker-output-" + name).daemon(true).start(this::pumpOutput);
                    this.channel = accept(server, p);
                } finally {
                    Files.deleteIfExists(sock);
                }
            } catch (IOException | RuntimeException | Error e) {   // a thread or the memory for it may be what there is no more of
                abandon(p, dir, shared);
                if (e instanceof IOException io) throw new UncheckedIOException("could not start worker " + name, io);
                throw unchecked(e);
            }
            ScheduledFuture<?> beats = null;
            try {
                this.writer = new Frames.Writer(channel, sharedDir, options.sharedMemoryThreshold, "p");
                writer.afterShared = () -> afterShared.run();
                Thread.ofPlatform().name("fornax-worker-writer-" + name).daemon(true).start(this::writeFrames);
                afterConnect.run();
                silence.heard();   // its start isn't silence: the start timeout has that
                long every = Math.max(1, saturated(options.heartbeat::toMillis));
                this.heartbeat = beats = HEARTBEATS.scheduleWithFixedDelay(this::beat, every, every, TimeUnit.MILLISECONDS);
                // after the heartbeat is set: a worker that dies at once has the reader call died(), which cancels it
                Thread.ofPlatform().name("fornax-worker-reader-" + name).daemon(true).start(this::readFrames);
            } catch (RuntimeException | Error e) {
                if (beats != null) beats.cancel(false);
                outbox.add(END);
                try { channel.close(); } catch (IOException ignored) {}
                abandon(p, dir, shared);
                throw e;
            }
        }

        private Path made(Path folder) {
            madeFolder.accept(folder);
            return folder;
        }

        /** What there is of a worker that couldn't be started. */
        private static void abandon(Process p, Path dir, Path shared) {
            if (p != null) p.destroyForcibly();
            deleteQuietly(dir);
            deleteQuietly(shared);
        }

        private List<String> command(Path sock, Path shared) {
            List<String> cmd = new ArrayList<>();
            if (launcher != null) cmd.addAll(launcher.prefix(sock, shared));
            cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            cmd.add("--enable-native-access=ALL-UNNAMED");
            // A crash report, not a core file. This is for the JVM's own crash handler only; WorkerMain sees to the rest.
            cmd.add("-XX:-CreateCoredumpOnCrash");
            cmd.add("-XX:ErrorFile=" + errorFile());
            for (String key : System.getProperties().stringPropertyNames().stream().sorted().toList())
                if (key.startsWith("fornax.") && !key.equals("fornax.isolation")) cmd.add("-D" + key + "=" + System.getProperty(key));
            cmd.add("-Dfornax.isolation=inprocess");
            cmd.addAll(options.jvmArgs);
            cmd.add("-cp");
            cmd.add(options.classPath != null ? options.classPath : System.getProperty("java.class.path"));
            cmd.add(WorkerMain.class.getName());
            cmd.add(passed ? WorkerMain.INHERITED : sock.toString());
            cmd.add(shared.toString());
            cmd.add(Integer.toString(options.sharedMemoryThreshold));
            return cmd;
        }

        /** The worker's connection, or a WorkerCrashedException if it exits or times out first. */
        private SocketChannel accept(ServerSocketChannel server, Process p) throws IOException {
            server.configureBlocking(false);
            long deadline = System.nanoTime() + options.startTimeout.toNanos();
            try (Selector sel = Selector.open()) {
                server.register(sel, SelectionKey.OP_ACCEPT);
                while (true) {
                    sel.select(50);
                    SocketChannel ch = server.accept();
                    if (ch != null) {
                        ch.configureBlocking(true);
                        return ch;
                    }
                    if (!p.isAlive() || System.nanoTime() > deadline) {
                        boolean exited = !p.isAlive();
                        if (!exited) p.destroyForcibly();
                        waitFor(p, Duration.ofSeconds(5));
                        joinQuietly(pump, 2000);
                        deleteQuietly(dir);
                        if (sharedDir != dir) deleteQuietly(sharedDir);
                        throw new WorkerCrashedException(name, p.pid(), exitCode(p),
                                exited ? "exited as it started" : "did not connect within " + options.startTimeout, tail());
                    }
                }
            }
        }

        private void pumpOutput() {
            try (InputStream in = process.getInputStream()) {
                readLines(in, MAX_LINE, line -> {
                    synchronized (tail) {
                        tail.addLast(line);
                        tailChars += line.length();
                        while (tail.size() > TAIL_LINES || tailChars > TAIL_CHARS) tailChars -= tail.removeFirst().length();
                    }
                    if (options.echoOutput) System.err.println(line);
                });
            } catch (IOException ignored) {
                // the process is gone
            }
        }

        List<String> tail() {
            synchronized (tail) { return new ArrayList<>(tail); }
        }

        /**
         * Reads what the worker sends, on one thread, and hands each frame to the call it is for. It never waits for a
         * caller: a call whose caller falls behind its events past {@link Options#eventBacklog}, or that is sent a payload
         * over {@link Options#maxPayload}, fails ({@link Pending#refuse}), and the worker's other calls and pings go on.
         */
        private void readFrames() {
            Throwable failure = null;
            try (Frames.Reader reader = new Frames.Reader(channel, sharedDir, options.maxPayload, Frames.WORKER_FILES)) {
                while (true) {
                    Frames.Head h = reader.readHead();
                    answered = true;
                    silence.heard();   // as soon as it says anything: a big answer's copy here is this JVM's time
                    Pending p = pending.get(h.id());   // none for a call that is over: what comes after it is dropped
                    if (p != null && p.ref != h.ref()) {   // not for the instance the call went to: dropped
                        if (!p.strayed) {
                            p.strayed = true;
                            System.getLogger(Worker.class.getName()).log(System.Logger.Level.WARNING, "worker " + name
                                    + " sent a frame for call " + h.id() + " that names another instance than the call's; it was dropped");
                        }
                        p = null;
                    }
                    byte[] payload;
                    try { payload = reader.payload(h); }   // read even when dropped: its slot is freed, its file deleted
                    catch (Frames.TooLarge e) {   // read whole, and not copied: the channel goes on
                        if (p != null) p.refuse(this, h.id(), new IllegalStateException("worker " + name + " sent " + e.getMessage()
                                + " (Worker.Options.maxPayload), so the call was cancelled"));
                        continue;
                    }
                    Frames.Frame f = new Frames.Frame(h.type(), h.id(), h.ref(), h.name(), payload);
                    silence.heard();
                    if (p != null) p.offer(f, this);
                }
            } catch (Frames.Malformed e) {   // nothing after it can be read: it is ended, as a crash
                malformed = e;
                failure = e;
                process.destroyForcibly();
            } catch (Throwable e) {  // anything that ends this thread must fail the calls waiting on it
                failure = e;
            }
            died(failure);
        }

        private void beat() {
            if (dead) return;
            if (passed && !answered) {   // connected before its JVM started: that start is timed as a start, not as silence
                if (System.nanoTime() - startedNanos > saturated(options.startTimeout::toNanos)) {
                    startTimedOut = true;
                    process.destroyForcibly();
                } else if (pingWaits.compareAndSet(false, true)) outbox.addFirst(PING);   // answered once it is up
                return;
            }
            if (silence.nanos() > timeoutNanos) {
                unresponsive = true;
                process.destroyForcibly();  // the reader sees the socket close, and reports the crash
                return;
            }
            if (pingWaits.compareAndSet(false, true)) outbox.addFirst(PING);   // ahead of what waits to be written
        }

        /**
         * Sends a frame, without waiting for it to be written. Its payload is copied here, on the sender's thread, into
         * the frame (into shared memory, if it is big), and only a frame that is whole is queued: so the writer never
         * waits for a copy, and a ping or a cancel goes out however long another call's copy takes. A frame that can't be
         * made throws, having sent nothing and kept no shared memory (unless the worker died meanwhile: then its call fails
         * with why); a cancel that can't is logged as a warning instead,
         * and its call goes on to its end. What waits to be written is as much as the callers have: each waits for its
         * answer, and the shared memory for big ones is a few slots, then a file each.
         */
        void send(byte type, long id, long ref, String method, byte[] payload) {
            java.nio.ByteBuffer[] frame;
            boolean interrupted = Thread.interrupted();   // a file channel for shared memory would close on it, failing the copy
            try {
                while (true) {
                    try {
                        beforeCopy.accept(payload);
                        frame = writer.prepare(type, id, ref, method, payload);
                        break;
                    } catch (java.nio.channels.ClosedByInterruptException e) {   // one that came during the copy, which gave back its memory
                        interrupted = true;
                        Thread.interrupted();
                    }
                }
            } catch (Throwable e) {   // no room in shared memory, or on the heap
                // It died meanwhile, unmapping its slots, or deleting the shared folder as it went: the reader fails the call with why
                // (a folder deleted under a worker that goes on, by a temp cleaner say, fails the call as below: it would wait for good)
                if (!channel.isOpen() || e instanceof java.nio.file.NoSuchFileException && goesSoon()) return;
                if (type != Frames.CANCEL) throw new IllegalStateException("could not send the call to worker " + name, e);
                try {
                    System.getLogger(Worker.class.getName()).log(System.Logger.Level.WARNING,
                            "a cancel could not be sent to worker " + name + ", so its call runs to its end: " + e);
                } catch (Throwable ignored) { /* no memory to say it with */ }
                return;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            outbox.add(new Outgoing(type, frame));
        }

        /** Whether it is gone within the time a going worker takes: its heartbeat's timeout (10 s at most), and 5 s more. */
        private boolean goesSoon() {
            long nanos = Math.min(timeoutNanos, TimeUnit.SECONDS.toNanos(10)) + TimeUnit.SECONDS.toNanos(5);
            try { return gone.await(nanos, TimeUnit.NANOSECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return dead; }
        }

        /**
         * Writes the frames callers made, on a thread of its own: an interrupt of the thread that writes to a channel, even
         * one from before, closes the channel, and a caller's interrupt must not end the worker under everyone else's calls.
         * It copies nothing but a ping.
         */
        private void writeFrames() {
            try {
                for (Outgoing o; (o = outbox.take()) != END; ) {
                    java.nio.ByteBuffer[] frame = o.frame;
                    if (o == PING) {
                        pingWaits.set(false);
                        try { frame = writer.prepare(Frames.PING, 0, 0, null, null); }
                        catch (Throwable e) { continue; }   // no heap for it: the next beat tries again
                    }
                    written.accept(o.type);
                    writer.write(frame);
                }
            } catch (Throwable e) {
                // what has been written of a frame can't be taken back
            } finally {
                try { channel.close(); } catch (IOException ignored) {}   // so that the reader fails the calls, however this ended
            }
        }

        /** @param ref the instance the call (an open, a free) is for, which its frames must name; 0 for a ping. */
        Pending register(long id, long ref) {
            Pending p = new Pending(ref);
            pending.put(id, p);
            if (dead) p.queue.add(death);  // it died just now: the reader has already failed the others
            return p;
        }

        /** The process is gone (or the socket broke): fail everything in flight with why. */
        private void died(Throwable cause) {
            heartbeat.cancel(false);
            try { channel.close(); } catch (IOException ignored) {}
            if (!waitFor(process, Duration.ofSeconds(stopping ? 5 : 10))) {
                process.destroyForcibly();
                waitFor(process, Duration.ofSeconds(5));
            }
            joinQuietly(pump, 2000);
            writer.close();
            RuntimeException why;
            if (stopping) {
                why = new IllegalStateException("worker " + name + " was closed");
            } else {
                String reason = startTimedOut ? "did not start within " + options.startTimeout
                        : unresponsive ? "stopped answering for " + options.heartbeatTimeout.toMillis() + " ms and was killed"
                        : malformed != null ? "sent what this JVM can't read (" + malformed.getMessage() + "), and was ended"
                        : ending ? process.isAlive() ? "was killed, as a computation in its model failed, but has not ended"
                                : "was ended: a computation in its model failed"
                        : process.isAlive() ? "closed its connection (" + cause + ")" : "crashed";
                why = new WorkerCrashedException(name, process.pid(), exitCode(process), reason, tail());
            }
            death = why;
            dead = true;
            outbox.add(END);
            lock.lock();
            try {
                boolean wasCurrent = current == this;
                if (wasCurrent) current = null;
                retiring.remove(this);   // one retired was counted as a crash when it was
                if (modelFailed && process.isAlive()) undead = process;
                if (wasCurrent && !stopping) crashed();
                changed.signalAll();
            } finally { lock.unlock(); }
            for (Pending p : pending.values()) p.queue.add(why);
            // its folders go before it counts as gone: once close() returns, its shared memory is deleted
            deleteQuietly(dir);
            if (sharedDir != dir) deleteQuietly(sharedDir);
            gone.countDown();
        }

        /** Whether it has gone, within 30 s; an interrupt doesn't cut the wait short. */
        private boolean awaitGone() {
            boolean interrupted = false;
            try {
                for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30); ; ) {
                    try { return gone.await(end - System.nanoTime(), TimeUnit.NANOSECONDS); }
                    catch (InterruptedException e) { interrupted = true; }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }

        /** Kills the worker, and waits for it to have gone. What the caller has to return or throw is not this one's to replace. */
        void endFailed() {
            process.destroyForcibly();
            try { channel.close(); } catch (IOException ignored) {}   // should the process not die, the reader still finds out
            awaitGone();
        }

        /** Closes the worker: EOF on its standard input and its socket makes it halt. */
        void stop() {
            stopping = true;
            try { OutputStream in = process.getOutputStream(); in.close(); } catch (IOException ignored) {}
            try { channel.close(); } catch (IOException ignored) {}
            if (!awaitGone()) throw new IllegalStateException("worker " + name + " did not finish dying");
        }
    }

    /** A frame made and waiting to be written: a ping is made as it is written. */
    private record Outgoing(byte type, java.nio.ByteBuffer[] frame) {}

    private static final Outgoing PING = new Outgoing(Frames.PING, null);
    private static final Outgoing END = new Outgoing((byte) 0, null);

    /** What an event waiting for its caller counts for against {@link Options#eventBacklog}, beside its payload. */
    static final int FRAME_COST = 128;

    /** The frames (or the crash) for one call, which its caller waits for. */
    private final class Pending {
        final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        /** The instance it was sent to (0 for a ping): a frame for it that names another is dropped. */
        final long ref;
        /** A frame naming another instance came for it, and was logged: the rest are dropped unsaid. Reader's thread. */
        boolean strayed;
        /** The bytes of the events in {@link #queue}, each with {@link #FRAME_COST}. */
        final AtomicLong backlog = new AtomicLong();
        /** Answered, or failed by the reader: nothing more is queued for it. Set and read on the reader's thread. */
        boolean over;
        boolean modelFailed;   // the worker said so (or that its device was lost), rather than the caller's consumer (whose own model may have)

        /**
         * On the reader's thread: queues a frame for the caller. An event is queued unless more than
         * {@link Options#eventBacklog} would then wait (one always fits when none waits); the answer always is, and
         * nothing after it.
         */
        void offer(Frames.Frame f, Incarnation inc) {
            if (over) return;
            if (f.type() != Frames.EVENT) {   // the answer: one payload, within maxPayload
                over = true;
                queue.add(f);
                return;
            }
            long cost = cost(f), held = backlog.get();
            if (held > 0 && held + cost > options.eventBacklog) {
                refuse(inc, f.id(), new StreamOverflowException("the caller fell behind this call's events: more than "
                        + options.eventBacklog + " bytes of them waited for it (Worker.Options.eventBacklog), so the call was cancelled"));
                return;
            }
            backlog.addAndGet(cost);
            queue.add(f);
        }

        /**
         * On the reader's thread: fails the call with {@code why}, dropping what waits for its caller, and cancels it in
         * the worker. What the worker sends for it from now on is read and dropped.
         */
        void refuse(Incarnation inc, long id, RuntimeException why) {
            if (over) return;
            over = true;
            queue.clear();
            backlog.set(0);
            queue.add(why);
            try { inc.send(Frames.CANCEL, id, 0, null, null); } catch (RuntimeException ignored) { /* it died: the call has failed anyway */ }
        }

        Pending(long ref) { this.ref = ref; }

        private static long cost(Frames.Frame f) { return (long) f.payload().length + FRAME_COST; }

        /**
         * Waits for the result, handing events to the caller's consumer on the caller's thread. A consumer that
         * throws stops the call: the exception goes to call (which ModelThread rethrows) or, without one, is thrown
         * once the worker has answered.
         */
        byte[] await(Consumer<byte[]> events, Call call, Incarnation inc) {
            Throwable failed = null;
            boolean interrupted = false;
            try {
                while (true) {
                    Object o;
                    try { o = queue.take(); }
                    catch (InterruptedException e) {
                        interrupted = true;
                        if (call != null) call.cancel();
                        continue;
                    }
                    if (o instanceof WorkerCrashedException w) throw w.copy();
                    if (o instanceof RuntimeException r) throw r;
                    Frames.Frame f = (Frames.Frame) o;
                    if (f.type() == Frames.EVENT) backlog.addAndGet(-cost(f));
                    switch (f.type()) {
                        case Frames.EVENT -> {
                            if (failed != null || events == null) continue;
                            try { events.accept(f.payload()); }
                            catch (Throwable t) {
                                failed = t;
                                if (call != null) call.fail(t);
                                else inc.send(Frames.CANCEL, f.id(), 0, null, null);
                            }
                        }
                        case Frames.RESULT, Frames.PONG -> {
                            if (failed != null && call == null) throwUnchecked(failed);
                            return f.payload();
                        }
                        case Frames.ERROR -> {
                            RuntimeException e = Frames.decodeError(f.payload());
                            // a lost device's failure as a load finds it is an IllegalStateException, not one of a model
                            modelFailed = e instanceof ModelFailedException || ModelFailedException.deviceLost(e.getMessage());
                            if (failed != null && call == null) {
                                if (!modelFailed) throwUnchecked(failed);
                                e.addSuppressed(failed);   // the failed model comes first, but the consumer's exception isn't lost
                            }
                            throw e;
                        }
                        default -> throw new IllegalStateException("unexpected frame " + f.type());
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    /** To throw: never returns. */
    private static RuntimeException unchecked(Throwable t) {
        throwUnchecked(t);
        return null;
    }

    private static void throwUnchecked(Throwable t) {
        if (t instanceof RuntimeException r) throw r;
        if (t instanceof Error e) throw e;
        throw new RuntimeException(t);
    }

    /**
     * One service in the worker: a loaded model. Calls run one at a time, in arrival order (or up to {@code lanes} at
     * once, for one opened with lanes). After a worker crash, the next call creates the service again in the new
     * worker (reloading its model) before it runs.
     */
    public final class Instance implements AutoCloseable {
        private final long id;
        private final String serviceClass;
        private final byte[] config;
        private final int lanes;
        private final Semaphore calls;                                        // fair: calls start in arrival order
        private final ReentrantLock opening = new ReentrantLock();
        private int openedIn = -1;              // guarded by opening: the worker generation it was created in
        private final Map<Long, Incarnation> inFlight = new ConcurrentHashMap<>();   // call id -> where it was sent
        private final Map<Call, Long> byCall = new ConcurrentHashMap<>();
        private final Map<Long, Boolean> sending = new ConcurrentHashMap<>();   // calls being copied: true once a cancel came
        private volatile boolean closed;
        private volatile Incarnation busyIn;   // the worker it is being loaded in or freed from, set under lock

        private Instance(long id, String serviceClass, byte[] config, int lanes) {
            this.id = id; this.serviceClass = serviceClass; this.config = config;
            this.lanes = lanes;
            this.calls = new Semaphore(lanes, true);
        }

        /** The worker this instance lives in. */
        public Worker worker() { return Worker.this; }

        /** How many calls run at once. */
        public int lanes() { return lanes; }

        /** {@link #invoke(String, byte[], Call, Consumer)} with no events and no Call. */
        public byte[] invoke(String method, byte[] args) { return invoke(method, args, null, null); }

        /**
         * Runs a call in the worker and waits for its result, blocking (a virtual thread unmounts meanwhile).
         * Events are handed to {@code events} on this thread, in order. A consumer that throws stops the call.
         * @param call the ModelThread call this runs in, if any: a consumer's exception is recorded there, and its
         *             cancel arrives through {@link #cancel()} or {@link #cancel(Call)} (pass {@code instance::cancel}
         *             as the ModelThread's native cancel, or for one with lanes as its per-call cancel)
         * @throws WorkerCrashedException if the worker died during the call (or while restarting for it)
         * @throws RuntimeException the worker's exception, as the same class where it is one rebuilt here
         *         ({@link IllegalStateException}, {@link java.util.concurrent.CancellationException}, ...; see
         *         {@link Worker#rebuilds}), else a {@link WorkerException} naming its class
         * @throws StreamOverflowException if the caller fell behind the call's events past {@link Options#eventBacklog}
         * @throws IllegalStateException if the worker sent a payload over {@link Options#maxPayload}
         */
        public byte[] invoke(String method, byte[] args, Call call, Consumer<byte[]> events) {
            calls.acquireUninterruptibly();
            try {
                if (closed) throw new IllegalStateException("this instance is closed");
                long callId = ids.incrementAndGet();
                Incarnation inc;
                while (true) {
                    inc = ensureOpen();
                    at.accept("found");
                    lock.lock();
                    try {
                        if (inc.admits()) {   // from here it won't be ended under the call, nor retired
                            sending.put(callId, false);   // before a cancel can find the call, or it would go out ahead of the call
                            inFlight.put(callId, inc);
                            break;
                        }
                    } finally { lock.unlock(); }
                    endIfIdle();   // its load may have been all that kept a retired one, and this call may be long in the next
                }
                Pending p = inc.register(callId, id);
                if (call != null) byCall.put(call, callId);
                try {
                    boolean queued = false;
                    try {
                        inc.send(Frames.CALL, callId, id, method, args);
                        queued = true;
                    } finally {
                        if (Boolean.TRUE.equals(sending.remove(callId)) && queued) cancel(callId, inc);   // one that came during its copy
                    }
                    if (call != null && call.stopRequested()) cancel(call);  // a cancel that came before it was sent
                    byte[] result = p.await(events, call, inc);
                    succeeded();
                    return result;
                } catch (RuntimeException e) {
                    if (!p.modelFailed) throw e;
                    throw failed(inc, e);
                } finally {
                    sending.remove(callId);
                    if (call != null) byCall.remove(call, callId);
                    inFlight.remove(callId);
                    inc.pending.remove(callId);
                }
            } finally {
                calls.release();
                endIfIdle();
            }
        }

        /**
         * Notes that this model failed in inc, which is then ended or retired ({@link #modelFailedIn}), and returns what its
         * caller is to throw: one that says the worker is ended. A lost device is the worker's, not this process's: its
         * message, which says to restart the application, would stop every load here ({@link ModelPool}), so it is only the
         * cause.
         */
        private ModelFailedException failed(Incarnation inc, RuntimeException e) {
            modelFailedIn(inc, id);
            var ended = new ModelFailedException(e instanceof ModelFailedException m && !m.deviceLost()
                    ? e.getMessage() + " (its worker is ended: the next call loads it in a new one)" : DEVICE_LOST);
            ended.initCause(e);   // the worker's, with its stack
            return ended;
        }

        /** Stops every call in flight, as the engine's own cancel does (an LLM returns the text so far). */
        public void cancel() {
            for (Map.Entry<Long, Incarnation> e : inFlight.entrySet()) cancel(e.getKey(), e.getValue());
        }

        /** Stops the call in flight for {@code call}, if any, and only that one. */
        public void cancel(Call call) {
            Long c = byCall.get(call);
            if (c == null) return;
            Incarnation inc = inFlight.get(c);
            if (inc != null) cancel(c, inc);
        }

        private void cancel(long callId, Incarnation inc) {
            if (inc.dead) return;
            // A call still being copied isn't queued yet: its cancel would reach the worker first, which doesn't know the
            // call and drops it. It is marked instead, and invoke sends it once the call is queued.
            if (sending.computeIfPresent(callId, (k, v) -> true) != null) return;
            try { inc.send(Frames.CANCEL, callId, 0, null, null); } catch (RuntimeException ignored) { /* it died: the call fails anyway */ }
        }

        /**
         * The running worker, with this service created in it. One that is being ended or was retired meanwhile has the
         * load go to the next.
         */
        private Incarnation ensureOpen() {
            opening.lock();
            try {
                while (true) {
                    Incarnation inc = running();
                    if (openedIn == inc.gen) return inc;
                    lock.lock();
                    try {
                        if (!inc.admits()) continue;
                        busyIn = inc;   // from here it won't be ended under the load, nor sent a new call
                    } finally { lock.unlock(); }
                    long callId = ids.incrementAndGet();
                    Pending p = inc.register(callId, id);
                    try {
                        inc.send(Frames.OPEN, callId, id, serviceClass, config);
                        p.await(null, null, inc);
                        openedIn = inc.gen;
                        return inc;
                    } catch (RuntimeException e) {
                        if (!p.modelFailed) throw e;
                        throw failed(inc, e);   // a load that found the device lost, or failed in a compute: the worker is ended too
                    } finally {
                        inc.pending.remove(callId);
                        busyIn = null;
                    }
                }
            } finally {
                opening.unlock();
            }
        }

        /** Frees the service in the worker (the worker keeps running), once the calls in flight return. Idempotent. */
        @Override public void close() {
            if (closed) return;
            cancel();
            calls.acquireUninterruptibly(lanes);
            opening.lock();
            try {
                if (closed) return;
                closed = true;
                Incarnation inc;
                lock.lock();
                try {
                    inc = current;
                    // one being ended frees it as it goes (a retired one is not current)
                    if (inc == null || inc.dead || !inc.admits() || openedIn != inc.gen) return;
                    busyIn = inc;   // from here it won't be ended under the free
                } finally { lock.unlock(); }
                long callId = ids.incrementAndGet();
                Pending p = inc.register(callId, id);
                boolean kept = false;
                try {
                    inc.send(Frames.FREE, callId, id, null, null);
                    p.await(null, null, inc);
                } catch (WorkerCrashedException | IllegalStateException e) {
                    kept = p.modelFailed;   // it couldn't be freed there; otherwise the worker went with it
                } finally {
                    inc.pending.remove(callId);
                    busyIn = null;
                }
                if (kept) modelFailedIn(inc, id);
            } finally {
                instances.remove(id);   // only now: it is in no worker's way once it is gone, and its free was in the way
                opening.unlock();
                calls.release(lanes);
                endIfIdle();
            }
        }
    }

    // ---- helpers ----

    /** Runs body on a thread nobody interrupts, and waits for it: an interrupted caller's would close the channels it opens. */
    private static <T> T onItsOwnThread(Supplier<T> body) {
        var done = new FutureTask<>(body::get);
        Thread.ofPlatform().name("fornax-worker-start").daemon(true).start(done);
        boolean interrupted = false;
        try {
            while (true) {
                try { return done.get(); }
                catch (InterruptedException e) { interrupted = true; }
                catch (ExecutionException e) {
                    Throwable t = e.getCause();
                    t.addSuppressed(new Throwable("the worker was started for a call from here"));   // t's own trace is of the other thread
                    throwUnchecked(t);
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static int exitCode(Process p) {
        try { return p.exitValue(); } catch (IllegalThreadStateException running) { return -1; }
    }

    private static boolean waitFor(Process p, Duration d) {
        try { return p.waitFor(d.toMillis(), TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return !p.isAlive(); }
    }

    private static void joinQuietly(Thread t, long millis) {
        if (t == null) return;
        try { t.join(millis); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // a temp directory; best effort
        }
    }
}
