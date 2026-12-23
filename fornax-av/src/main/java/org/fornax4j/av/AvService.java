package org.fornax4j.av;

import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.fornax4j.Call;
import org.fornax4j.Wire;
import org.fornax4j.WorkerMain;
import org.fornax4j.WorkerService;

/**
 * fornax-av's side of its worker process: what {@link AudioDecoder} opens there. Not for direct use: it refuses to be
 * made anywhere but in a Fornax worker, so nothing decodes in an application's own process.
 *
 * <p>Made once per worker process: it loads ffmpeg and the shim, then sets its limits and checks its confinement
 * ({@link Sandbox}), before any input arrives. Methods: {@code decode} and {@code probe} (one input, given whole), and {@code stream.open},
 * {@code stream.feed}, {@code stream.pull}, {@code stream.finish} and {@code stream.close}. Decoded PCM goes back as
 * events of interleaved little-endian floats, never held whole here: the worker's heap is small. For the same reason
 * everything its streams hold has one budget (an eighth of its heap by default), kept here and not only by the caller:
 * the input fed and not yet read and the PCM decoded and not yet pulled, across all its streams ({@code Budget}). A
 * decoder pauses while its next block doesn't fit, until a pull makes room; a feed that doesn't fit is refused, and
 * the stream lives on.
 */
public final class AvService implements WorkerService {
    /** The exit code of a worker that ended itself because a decode didn't stop at its time limit. */
    static final int STUCK = 86;
    /** How long past its time limit a decode may run before its worker is ended. */
    static final long GRACE_NANOS = TimeUnit.SECONDS.toNanos(2);
    /** PCM per event: about 1 MiB. */
    private static final int EVENT_FLOATS = 256 << 10;

    private final Shim shim;
    private final Map<Long, Session> sessions = new ConcurrentHashMap<>();
    /** Streams whose decoding thread runs, closed ones too: for tests, which wait until none of them is working. */
    private final Set<Session> live = ConcurrentHashMap.newKeySet();
    /** What the streams hold, across all of them. */
    private final Budget budget;
    /** Streams' ids, from a random start: a stream from an earlier worker never names one in this (a crash, then a restart). */
    private final AtomicLong ids = new AtomicLong(java.util.concurrent.ThreadLocalRandom.current().nextLong());

    public AvService(byte[] config) {
        if (WorkerMain.sharedDirectory().isEmpty())
            throw new IllegalStateException("fornax-av decodes only in its worker process: use org.fornax4j.av.AudioDecoder");
        Wire.In in = new Wire.In(config);
        Confinement confinement = Confinement.decode(in.bytes());
        int abi = in.integer();
        String unconfined = in.string();
        long bytes = in.longValue();
        if (bytes < 1) throw new IllegalArgumentException("fornax-av's worker needs a stream budget of at least 1 byte, not " + bytes);
        budget = new Budget(bytes);
        shim = Shim.load();
        Sandbox.apply(shim, confinement, abi, unconfined);
        Guard.start();
    }

    @Override public byte[] call(String method, byte[] args, Call call, Consumer<byte[]> events) {
        Wire.In in = new Wire.In(args);
        return switch (method) {
            case "decode" -> decode(in, events);
            case "probe" -> probe(in);
            case "stream.open" -> streamOpen(in);
            case "stream.feed" -> { Session s = session(in); yield s == null ? gone() : s.feed(in.bytes()); }
            case "stream.pull" -> { Session s = session(in); yield s == null ? gone() : s.pull(events); }
            case "stream.finish" -> { Session s = session(in); yield s == null ? gone() : s.finish(events); }
            case "stream.close" -> { Session s = sessions.remove(in.longValue()); if (s != null) s.close(); yield ok(0); }
            case "confinement" -> new Wire.Out().string(Sandbox.applied()).toBytes();
            case "streams" -> budget.held(sessions.size());   // for tests
            case "streams.working" -> new Wire.Out().integer((int) live.stream().filter(Session::working).count()).toBytes();   // for tests
            default -> throw new IllegalArgumentException("fornax-av's worker has no method " + method);
        };
    }

    // ---- one input, whole ----

    private byte[] decode(Wire.In in, Consumer<byte[]> events) {
        Decoding.Limits limits = Decoding.Limits.read(in);
        byte[] input = in.bytes();
        try (Decoding d = new Decoding(shim, limits, new Decoding.Bytes(input))) {
            Guard.watch(d);
            try {
                AudioInfo info = d.open();
                Batcher out = new Batcher(events);
                boolean[] first = {true};
                d.run(block -> {
                    if (first[0]) { events.accept(infoEvent(info, d.outRate, d.outChannels)); first[0] = false; }
                    out.add(block);
                });
                out.flush();
                return ok(d.frames);
            } finally {
                Guard.unwatch(d);
            }
        } catch (Decoding.Failure f) {
            return failed(f);
        }
    }

    private byte[] probe(Wire.In in) {
        Decoding.Limits limits = Decoding.Limits.read(in);
        byte[] input = in.bytes();
        try (Decoding d = new Decoding(shim, limits, new Decoding.Bytes(input))) {
            Guard.watch(d);
            try {
                return info(ok(0), d.open());
            } finally {
                Guard.unwatch(d);
            }
        } catch (Decoding.Failure f) {
            return failed(f);
        }
    }

    // ---- streams ----

    private byte[] streamOpen(Wire.In in) {
        Decoding.Limits limits = Decoding.Limits.read(in);
        long id = ids.incrementAndGet();
        Session s = new Session(limits);
        sessions.put(id, s);
        s.start();
        return new Wire.Out().integer(0).string("").longValue(0).longValue(id).toBytes();
    }

    /** The stream, or null when this worker hasn't got it: it was in one that has ended. */
    private Session session(Wire.In in) { return sessions.get(in.longValue()); }

    /** The most unread input the streams may hold: half the budget (rounded up), so that the rest is always room for PCM. */
    static long inputShare(long budget) { return budget - budget / 2; }

    /** Why a chunk larger than the budget's share for unread input is refused: it would be every time. */
    static String tooBigForBudget(long chunk, long budget) {
        return "this chunk of " + chunk + " bytes is larger than the most unread input the decoder's streams may hold (" + inputShare(budget)
                + " bytes, half its stream budget of " + budget + "), so it is refused every time: feed it in smaller chunks (the stream goes on)";
    }

    /** Why a feed is refused when the worker's streams hold their budget's worth. */
    static String backlogged(long budget) {
        return "the decoder's streams hold too much unread input and unpulled audio (its stream budget is " + budget + " bytes): pull from,"
                + " finish or close a stream, then feed this chunk again (the stream goes on)";
    }

    private static byte[] gone() {
        return failed(new Decoding.Failure(AvException.Reason.DECODER_CRASHED,
                "the worker this stream was decoding in has ended (a crash, or a decode past its time limit): the decoder's next stream starts a new one"));
    }

    /**
     * What the streams hold, across all of them, against one budget: input fed and not yet read whole by its decoder
     * ({@link #unread}), and PCM decoded and not yet pulled ({@link #pcm}). Together they stay within {@link #bytes};
     * unread input alone within half of it ({@link #inputShare}), so that once everything decoded has been pulled there
     * is always room for a decoder's next block, and no stream's decoding waits on input that nothing will read.
     *
     * <p>A feed that doesn't fit is refused. A decoder whose next block doesn't fit pauses in {@link #takePcm}, on this
     * monitor, until it does: a pull ({@link #releasePcm}) or a read of input ({@link #releaseInput}) wakes it, and so
     * does {@link #wake} (its stream cancelled, closed, finishing, or the worker's service closing). Two exceptions, so
     * a decoder never waits on room that nothing will free: a block is let in when no PCM is held at all (a budget too
     * small for one block, under half of it, would stop every stream), and a stream being finished may hold one block
     * past the budget while its finish takes it (the finish is the one call running, and waits for its stream's end).
     *
     * <p>The lock order is a stream's, then its input's, then this: nothing here takes another lock.
     */
    private static final class Budget {
        final long bytes;
        private long unread, pcm;   // guarded by this
        private int paused;         // decoders waiting for room, guarded by this

        Budget(long bytes) { this.bytes = bytes; }

        /** Takes {@code n} bytes for input fed, if they fit. */
        synchronized boolean takeInput(long n) {
            if (unread + n > inputShare(bytes) || unread + pcm + n > bytes) return false;
            unread += n;
            return true;
        }

        synchronized void releaseInput(long n) {
            if (n == 0) return;
            unread -= n;
            notifyAll();
        }

        /**
         * Takes {@code n} bytes for a block of PCM, pausing until they fit, or {@code past} says the stream may hold the
         * block anyway (it is being finished): false, and nothing taken, when decoding was cancelled meanwhile.
         */
        synchronized boolean takePcm(long n, Decoding d, java.util.function.BooleanSupplier past) {
            if (!fits(n) && !past.getAsBoolean() && !d.cancelled) {
                paused++;
                d.pausedFor = n;
                d.waiting(true);   // this wait for a pull isn't decoding time
                try {
                    while (!fits(n) && !past.getAsBoolean() && !d.cancelled) wait(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                } finally {
                    d.waiting(false);
                    d.pausedFor = 0;
                    paused--;
                }
            }
            if (d.cancelled) return false;
            pcm += n;
            return true;
        }

        private boolean fits(long n) { return unread + pcm + n <= bytes || pcm == 0; }

        /** For tests: {@code d} is paused for room, and stays so until a call makes some (not just woken to look). */
        synchronized boolean pausedNow(Decoding d, java.util.function.BooleanSupplier past) {
            return d.pausedFor != 0 && !fits(d.pausedFor) && !past.getAsBoolean() && !d.cancelled;
        }

        synchronized void releasePcm(long n) {
            if (n == 0) return;
            pcm -= n;
            notifyAll();
        }

        /** Wakes paused decoders to look again: their stream cancelled or finishing. */
        synchronized void wake() { notifyAll(); }

        /** For tests: the streams, unread input, unpulled PCM, paused decoders and the budget. */
        synchronized byte[] held(int streams) {
            return new Wire.Out().integer(streams).longValue(unread).longValue(pcm).integer(paused).longValue(bytes).toBytes();
        }
    }

    /**
     * A stream's input, fed chunk by chunk: reads wait for the next one, and that wait isn't decoding time. Each chunk
     * holds its bytes of the budget, as unread input, until it has been read whole, or the stream is done with
     * ({@link #discard}).
     */
    private final class Chunks implements Decoding.Source {
        private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
        private int at;            // in the first chunk
        private boolean ended, discarded;
        private long held;         // bytes of the budget the chunks hold
        private boolean reading;   // its decoder waits in read for the next chunk

        /** Queues {@code b} for the decoder: false, and nothing queued, when it doesn't fit the budget. */
        synchronized boolean add(byte[] b) {
            if (b.length == 0 || discarded) return true;   // a stream whose decoding has ended reads no more
            if (!budget.takeInput(b.length)) return false;
            chunks.add(b);
            held += b.length;
            notifyAll();
            return true;
        }

        synchronized void end() { ended = true; notifyAll(); }

        /** For tests: {@code d} waits for the next chunk, and waits on until a call feeds, ends or cancels it. */
        synchronized boolean waitingNow(Decoding d) { return reading && chunks.isEmpty() && !ended && !d.cancelled; }

        /** No more is read: what is queued is dropped, and its bytes go back to the budget. */
        synchronized void discard() {
            ended = discarded = true;
            chunks.clear();
            at = 0;
            budget.releaseInput(held);
            held = 0;
            notifyAll();
        }

        @Override public synchronized int read(MemorySegment buf, int size, Decoding d) {
            if (chunks.isEmpty() && !ended) {
                d.waiting(true);
                reading = true;
                try {
                    while (chunks.isEmpty() && !ended && !d.cancelled) wait(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                } finally {
                    reading = false;
                    d.waiting(false);
                }
            }
            if (d.cancelled) return -1;
            if (chunks.isEmpty()) return 0;
            byte[] c = chunks.getFirst();
            int n = Math.min(size, c.length - at);
            MemorySegment.copy(c, at, buf, java.lang.foreign.ValueLayout.JAVA_BYTE, 0, n);
            at += n;
            if (at == c.length) {
                chunks.removeFirst();
                at = 0;
                held -= c.length;
                budget.releaseInput(c.length);
            }
            return n;
        }
    }

    /** One stream: its input, the thread that decodes it, and the PCM waiting for a pull. */
    private final class Session {
        final Decoding.Limits limits;
        final Chunks input = new Chunks();
        final ArrayDeque<float[]> output = new ArrayDeque<>();   // guarded by this
        long fed;
        AudioInfo info;
        boolean infoSent;
        int outRate, outChannels;
        Decoding.Failure failure;
        boolean ended;
        Decoding decoding;
        Thread thread;
        /** Bytes of the budget the PCM in {@link #output} holds: written under this, read by a paused decoder without it. */
        volatile long pcm;
        /** The caller waits in {@link #finish} for the stream's end, taking each block as it comes. */
        volatile boolean finishing;
        /** Forgotten: what it held has gone back to the budget, and a block decoded from now on is dropped. */
        boolean forgotten;   // guarded by this

        Session(Decoding.Limits limits) { this.limits = limits; }

        void start() {
            live.add(this);
            try {
                thread = Thread.ofPlatform().name("fornax-av-stream").daemon(true).start(this::decode);
            } catch (RuntimeException | Error e) {
                live.remove(this);   // no thread: nothing of it runs
                throw e;
            }
        }

        /**
         * For tests: its decoding is working, not waiting for input or for room, nor ended. A stream not working holds
         * what it holds until a call changes it, so a test that waits until none is working sees what it asserts. A
         * decoder woken to look again (a feed, a pull, a close) is working until it waits once more: the wait's own
         * condition is looked at, under the monitor it waits on, not the mark it clears only once it runs again.
         */
        synchronized boolean working() {
            Thread t = thread;
            if (t != null && !t.isAlive()) return false;
            Decoding d = decoding;
            return d == null || !(input.waitingNow(d) || budget.pausedNow(d, this::mayPassBudget));
        }

        /** Its caller waits in finish with nothing queued: its decoder may take its next block past the budget. */
        private boolean mayPassBudget() { return finishing && pcm == 0; }

        private void decode() {
            try {
                decodeToEnd();
            } finally {
                live.remove(this);   // nothing it holds changes from here, even past an Error from the shim
            }
        }

        private void decodeToEnd() {
            Decoding.Failure f = null;
            try (Decoding d = new Decoding(shim, limits, input)) {
                synchronized (this) {
                    decoding = d;
                    if (forgotten) d.cancelled = true;   // closed before its decoding began: it never pauses for room
                }
                Guard.watch(d);
                try {
                    AudioInfo i = d.open();
                    d.run(block -> offer(d, i, block));
                } finally {
                    Guard.unwatch(d);
                }
            } catch (Decoding.Failure e) {
                f = e;
            } catch (RuntimeException e) {
                f = new Decoding.Failure(AvException.Reason.CORRUPT, "fornax-av's worker failed decoding the stream: " + e.getMessage());
            }
            input.discard();   // nothing reads it now: its bytes go back to the budget
            synchronized (this) {
                if (failure == null) failure = f;   // a limit feed found stopped it: that, not the stop it caused
                ended = true;
                notifyAll();
            }
        }

        /**
         * Queues a block for the next pull once the budget has room for it: until then decoding pauses, holding no lock of
         * the stream's, so its feeds, pulls, finish and close go on meanwhile ({@link Budget#takePcm}). While its caller
         * waits in finish, a stream with nothing queued may take its next block past the budget: finish takes it at once.
         */
        private void offer(Decoding d, AudioInfo i, float[] block) {
            synchronized (this) {
                if (info == null) { info = i; outRate = d.outRate; outChannels = d.outChannels; }
            }
            long n = (long) block.length * Float.BYTES;
            if (!budget.takePcm(n, d, this::mayPassBudget)) return;   // cancelled: nothing more is wanted
            synchronized (this) {
                if (forgotten) {   // forgotten while it paused: what it took goes straight back
                    budget.releasePcm(n);
                    return;
                }
                output.add(block);
                pcm += n;
                notifyAll();
            }
        }

        /**
         * Queues a chunk. Past the stream's own input limit the stream fails; past the worker's stream budget (or its
         * share for unread input) only this feed is refused (BACKLOGGED, nothing of it taken), and the stream goes on.
         */
        synchronized byte[] feed(byte[] chunk) {
            if (failure != null) return told();
            if (fed + chunk.length > limits.maxInputBytes()) {
                failure = new Decoding.Failure(AvException.Reason.TOO_LARGE, "the stream is over its limit of " + limits.maxInputBytes() + " bytes");
                return told();
            }
            if (chunk.length > inputShare(budget.bytes))
                return failed(new Decoding.Failure(AvException.Reason.BACKLOGGED, tooBigForBudget(chunk.length, budget.bytes)));
            if (!input.add(chunk)) return failed(new Decoding.Failure(AvException.Reason.BACKLOGGED, backlogged(budget.bytes)));
            fed += chunk.length;
            return ok(0);
        }

        /** What has been decoded so far, as events. */
        byte[] pull(Consumer<byte[]> events) {
            drain(events);
            synchronized (this) { return failure != null ? told() : ok(0); }
        }

        /**
         * Its failure, as its caller is told it: that fails the stream there for good, with no further call for it, so
         * it is forgotten here, with the input and PCM it holds.
         */
        private synchronized byte[] told() {
            forget();
            return failed(failure);
        }

        /**
         * Stops decoding, and drops the stream with what it holds: its input and its PCM go back to the budget at once,
         * once (it may be forgotten more than once: a failure told, then a close).
         */
        synchronized void forget() {
            cancel();
            input.discard();
            if (!forgotten) {
                forgotten = true;
                output.clear();
                budget.releasePcm(pcm);
                pcm = 0;
            }
            sessions.values().remove(this);
        }

        /** The input's end: everything left, as events, once decoding is done. */
        byte[] finish(Consumer<byte[]> events) {
            input.end();
            finishing = true;
            budget.wake();   // a paused decoder may go on now: this call takes its blocks as they come
            while (true) {
                drain(events);
                synchronized (this) {
                    if (ended && output.isEmpty()) {
                        forget();
                        return failure != null ? failed(failure) : ok(0);
                    }
                    if (output.isEmpty()) {
                        try { wait(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return failed(new Decoding.Failure(AvException.Reason.TIMED_OUT, "interrupted")); }
                    }
                }
            }
        }

        private void drain(Consumer<byte[]> events) {
            Batcher out = new Batcher(events);
            while (true) {
                float[] block;
                synchronized (this) {
                    if (info != null && !infoSent) { events.accept(infoEvent(info, outRate, outChannels)); infoSent = true; }
                    block = output.poll();
                    if (block == null) break;
                    long n = (long) block.length * Float.BYTES;
                    pcm -= n;
                    budget.releasePcm(n);   // wakes paused decoders: this one's, and any other stream's
                    notifyAll();
                }
                out.add(block);
            }
            out.flush();
        }

        synchronized void cancel() {
            if (decoding != null) decoding.cancelled = true;
            input.end();
            notifyAll();
            budget.wake();   // its decoder, if paused for room, sees it is cancelled
        }

        void close() { forget(); }
    }

    // ---- what goes back ----

    /** Blocks of PCM, sent in events of about {@link #EVENT_FLOATS} floats. */
    private static final class Batcher {
        private final Consumer<byte[]> events;
        private float[] buf = new float[EVENT_FLOATS];
        private int n;

        Batcher(Consumer<byte[]> events) { this.events = events; }

        void add(float[] block) {
            int at = 0;
            while (at < block.length) {
                int k = Math.min(block.length - at, buf.length - n);
                System.arraycopy(block, at, buf, n, k);
                n += k;
                at += k;
                if (n == buf.length) flush();
            }
        }

        void flush() {
            if (n == 0) return;
            byte[] e = new byte[1 + n * Float.BYTES];
            e[0] = PCM;
            ByteBuffer.wrap(e, 1, n * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(buf, 0, n);
            events.accept(e);
            n = 0;
        }
    }

    static final byte INFO = 0, PCM = 1;

    private static byte[] infoEvent(AudioInfo i, int outRate, int outChannels) {
        Wire.Out o = new Wire.Out();
        o.integer(outRate).integer(outChannels);
        byte[] b = info(o.toBytes(), i);
        byte[] e = new byte[b.length + 1];
        e[0] = INFO;
        System.arraycopy(b, 0, e, 1, b.length);
        return e;
    }

    /** {@code head}, then the info. */
    private static byte[] info(byte[] head, AudioInfo i) {
        Wire.Out o = new Wire.Out();
        o.string(i.container()).string(i.codec()).integer(i.channels()).integer(i.sampleRate()).longValue(i.durationMicros());
        byte[] tail = o.toBytes();
        byte[] all = new byte[head.length + tail.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(tail, 0, all, head.length, tail.length);
        return all;
    }

    /** A result: 0 and the frames decoded. */
    private static byte[] ok(long frames) { return new Wire.Out().integer(0).string("").longValue(frames).toBytes(); }

    /** A failed result: the reason (its ordinal + 1) and the message. */
    private static byte[] failed(Decoding.Failure f) {
        return new Wire.Out().integer(f.reason.ordinal() + 1).string(f.getMessage()).longValue(0).toBytes();
    }

    /**
     * Ends the worker when a decode runs on past its time limit by {@link #GRACE_NANOS}: a decoder stuck where the
     * interrupt callback isn't asked. Its caller sees the worker go, as {@link AvException.Reason#TIMED_OUT}.
     */
    private static final class Guard {
        private static final java.util.Set<Decoding> WATCHED = ConcurrentHashMap.newKeySet();
        private static boolean started;

        static synchronized void start() {
            if (started) return;
            started = true;
            Thread.ofPlatform().name("fornax-av-guard").daemon(true).start(() -> {
                while (true) {
                    for (Decoding d : WATCHED) {
                        long limit = d.limits.timeLimitNanos();
                        if (!d.done() && limit < Long.MAX_VALUE - GRACE_NANOS && d.busyNanos() > limit + GRACE_NANOS) {
                            System.err.println("fornax-av: a decode didn't stop at its time limit; ending this worker");
                            Runtime.getRuntime().halt(STUCK);
                        }
                    }
                    try { Thread.sleep(100); } catch (InterruptedException e) { return; }
                }
            });
        }

        static void watch(Decoding d) { WATCHED.add(d); }

        static void unwatch(Decoding d) { WATCHED.remove(d); }
    }

    @Override public void close() {
        sessions.values().forEach(Session::close);
        sessions.clear();
    }
}
