package org.fornax4j.llama;

import org.fornax4j.Wire;
import org.fornax4j.Worker;
import org.fornax4j.WorkerCrashedException;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Reads GGUF headers in a helper process, a {@link Worker} hosting a {@link HeaderService}, rather than in this JVM:
 * what {@code fornax.isolation=process} asks of a listing and of the server's KV cache sizing. A header, and the chat
 * template in it, come from a downloaded file, which is untrusted input: read in the helper, a crash or a hang in the
 * parser takes down the helper and not the application. The helper opens the engine library without its GPU check,
 * so listing models never reaches the GPU driver, there or here. It also lists the devices ({@link Devices#list}) under
 * {@code fornax.isolation=process}, which does reach it, there: a driver that crashes takes the helper down, not this JVM.
 *
 * <p>The helper starts on the first read and ends once none has come for {@code idle}, so a listing pays for one JVM's
 * start, and {@link ChatTemplates} keeps each file's reading until the file changes. Reads run one at a time. A read
 * that crashes the helper, or takes longer than {@code timeout} (the helper is then ended), leaves that file
 * unreadable, and kept: the same bytes would do it again.
 */
final class HeaderReader implements AutoCloseable {
    /**
     * The one every provider shares, of every runtime in the JVM: so its worker starts with the defaults, no runtime's
     * environment edit ({@link Worker.Options#environmentEdit}, #1273), whichever runtime's read starts it. It reads
     * the files it is given, wherever they are, and loads no model.
     */
    static final HeaderReader SHARED = new HeaderReader(HeaderService.class.getName(), Duration.ofSeconds(30),
            Duration.ofSeconds(20), Worker.Options.DEFAULT);

    private final String service;
    private final Duration idle;
    private final Duration timeout;
    private final Worker.Options options;
    /** Whose turn it is: one read at a time, so a read's time limit counts only its own time. */
    private final ReentrantLock turn = new ReentrantLock(true);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "fornax-header-reader");
        t.setDaemon(true);
        return t;
    });
    private final Object lock = new Object();
    private Worker worker;
    private Worker.Instance instance;
    private ScheduledFuture<?> idleEnd;
    private boolean closed;

    /**
     * @param service the {@link org.fornax4j.WorkerService} to host: {@link HeaderService}, but in tests
     * @param idle    how long the helper waits for the next read before it ends
     * @param timeout how long one read may take before the helper is ended under it
     */
    HeaderReader(String service, Duration idle, Duration timeout, Worker.Options options) {
        this.service = service;
        this.idle = idle;
        this.timeout = timeout;
        this.options = options;
    }

    /** The options its worker starts with. */
    Worker.Options options() { return options; }

    /** What the file's chat template can do, read in the helper. Never throws for the file: it is unreadable instead. */
    ChatTemplates.Read chatTraits(Path gguf) {
        byte[] out;
        try { out = invoke("chatTraits", new Wire.Out().string(gguf.toString()).toBytes(), HEADER); }
        catch (Failed f) { return new ChatTemplates.Read(ChatTemplates.UNREADABLE, f.getMessage(), true); }
        catch (RuntimeException e) {   // the helper couldn't start, or was closed: nothing said of the file
            return new ChatTemplates.Read(ChatTemplates.UNREADABLE, "the helper process that reads headers failed: " + e.getMessage(), false);
        }
        return HeaderService.decode(out);
    }

    /**
     * The KV cache's bytes, as {@link LlamaModel#kvCacheBytes(String, int, int, boolean)} says, read in the helper.
     * @throws GgufHeaders.Unreadable if the file can't be read as a GGUF, or crashed or hung the helper reading it
     * @throws RuntimeException        if the helper couldn't start, or the reader is closed: nothing said of the file
     */
    long kvBytes(String gguf, int contextTokens, int sequences, boolean fullWindowCache) {
        byte[] out;
        try {
            out = invoke("kvBytes", new Wire.Out().string(gguf).integer(contextTokens).integer(sequences).bool(fullWindowCache)
                    .toBytes(), HEADER);
        }
        catch (Failed f) { throw new GgufHeaders.Unreadable(gguf + ": " + f.getMessage()); }
        Wire.In in = new Wire.In(out);
        if (!in.bool()) throw new GgufHeaders.Unreadable(in.string());
        return in.longValue();
    }

    /**
     * The devices ggml would run a model on, as {@link Devices#list} says them, listed in the helper: the engine's JSON.
     * @throws IllegalStateException if the helper couldn't list them: the library failed, or the helper crashed or hung
     * @throws RuntimeException      if the helper couldn't start, or the reader is closed
     */
    String devices() {
        try { return new Wire.In(invoke("devices", new byte[0], "the devices")).string(); }
        catch (Failed f) { throw new IllegalStateException(f.getMessage()); }
    }

    /** What a header read is of, as its failures say it. */
    private static final String HEADER = "its header";

    /** A read the helper didn't finish: it crashed, or took too long. Either is said of what was being read. */
    private static final class Failed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Failed(String message) { super(message, null, false, false); }
    }

    /** Calls the helper's {@code method}; {@code what} is what it reads, as a failure says it ("its header"). */
    private byte[] invoke(String method, byte[] args, String what) {
        turn.lock();
        try {
            Worker w;
            Worker.Instance inst;
            synchronized (lock) {
                if (closed) throw new IllegalStateException("the header reader is closed");
                if (idleEnd != null) { idleEnd.cancel(false); idleEnd = null; }
                if (worker == null) {   // kept only once it has started: one that couldn't is tried again on the next read
                    Worker fresh = new Worker("fornax-headers", options);
                    try { instance = fresh.open(service, new byte[0]); }
                    catch (RuntimeException | Error e) { fresh.close(); throw e; }
                    worker = fresh;
                }
                w = worker;
                inst = instance;
            }
            AtomicBoolean late = new AtomicBoolean();
            ScheduledFuture<?> watchdog = timer.schedule(() -> { late.set(true); end(w); }, timeout.toMillis(), TimeUnit.MILLISECONDS);
            try {
                return inst.invoke(method, args);
            } catch (WorkerCrashedException e) {
                if (late.get()) throw tooLong(what);
                end(w);   // the next read starts a new one, without the worker's backoff, which would count against its time limit
                throw new Failed("the helper process reading " + what + " crashed (" + e.getMessage() + ")");
            } catch (RuntimeException e) {
                if (late.get()) throw tooLong(what);
                throw e;
            } finally {
                watchdog.cancel(false);
            }
        } finally {
            synchronized (lock) {
                if (worker != null && !closed && !turn.hasQueuedThreads())
                    idleEnd = timer.schedule(this::endIfIdle, idle.toMillis(), TimeUnit.MILLISECONDS);
            }
            turn.unlock();
        }
    }

    private Failed tooLong(String what) {
        return new Failed("reading " + what + " took longer than " + timeout.toSeconds() + " s, and the helper process reading it was ended");
    }

    /** Ends {@code w} if it is still the helper: a read under it fails, and the next read starts a new one. */
    private void end(Worker w) {
        synchronized (lock) {
            if (worker != w) return;
            worker = null;
            instance = null;
        }
        w.close();
    }

    private void endIfIdle() {
        Worker w;
        synchronized (lock) {   // let go of it here: a read that takes its turn after starts a new one, not this one
            if (worker == null || turn.isLocked() || turn.hasQueuedThreads()) return;
            w = worker;
            worker = null;
            instance = null;
        }
        w.close();
    }

    /** Whether a helper process is up: for tests. */
    boolean running() {
        synchronized (lock) { return worker != null; }
    }

    /** The helper's process id, or -1 with none up: for tests. */
    long pid() {
        synchronized (lock) { return worker == null ? -1 : worker.pid(); }
    }

    /** Ends the helper; reads after fail. */
    @Override public void close() {
        Worker w;
        synchronized (lock) {
            closed = true;
            w = worker;
            worker = null;
            instance = null;
        }
        if (w != null) w.close();
        timer.shutdownNow();
    }
}
