package org.fornax4j.av;

import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Map;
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
 * events of interleaved little-endian floats, never held whole here: the worker's heap is small. For the same reason the
 * stream input it holds unread, across all its streams, has a budget (an eighth of its heap by default): a feed past it is
 * refused, here and not only by the caller, and the stream lives on.
 */
public final class AvService implements WorkerService {
    /** The exit code of a worker that ended itself because a decode didn't stop at its time limit. */
    static final int STUCK = 86;
    /** How long past its time limit a decode may run before its worker is ended. */
    static final long GRACE_NANOS = TimeUnit.SECONDS.toNanos(2);
    /** PCM a stream holds for its next pull before its decoding waits: 16 MiB. */
    private static final long BACKLOG = 16L << 20;
    /** PCM per event: about 1 MiB. */
    private static final int EVENT_FLOATS = 256 << 10;

    private final Shim shim;
    private final Map<Long, Session> sessions = new ConcurrentHashMap<>();
    /** The most bytes of stream input held unread, across all streams. */
    private final long budget;
    /** Stream input held unread now, across all streams: chunks fed and not yet read whole by their decoders. */
    private final AtomicLong unread = new AtomicLong();
    /** Streams' ids, from a random start: a stream from an earlier worker never names one in this (a crash, then a restart). */
    private final AtomicLong ids = new AtomicLong(java.util.concurrent.ThreadLocalRandom.current().nextLong());

    public AvService(byte[] config) {
        if (WorkerMain.sharedDirectory().isEmpty())
            throw new IllegalStateException("fornax-av decodes only in its worker process: use org.fornax4j.av.AudioDecoder");
        Wire.In in = new Wire.In(config);
        Confinement confinement = Confinement.decode(in.bytes());
        int abi = in.integer();
        String unconfined = in.string();
        budget = in.longValue();
        if (budget < 1) throw new IllegalArgumentException("fornax-av's worker needs a stream input budget of at least 1 byte, not " + budget);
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
            case "streams" -> new Wire.Out().integer(sessions.size()).longValue(unread.get()).toBytes();   // for tests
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

    /** Why a chunk larger than the whole budget is refused: it would be every time. */
    static String tooBigForBudget(long chunk, long budget) {
        return "this chunk of " + chunk + " bytes is larger than the decoder's whole budget for unread stream input (" + budget
                + " bytes), so it is refused every time: feed it in smaller chunks (the stream goes on)";
    }

    /** Why a feed is refused when the worker's streams hold their budget's worth of unread input. */
    static String backlogged(long budget) {
        return "the decoder's streams hold too much unread input (its budget is " + budget + " bytes): pull from, finish or close a stream"
                + " so its decoder reads what it holds, then feed this chunk again (the stream goes on)";
    }

    private static byte[] gone() {
        return failed(new Decoding.Failure(AvException.Reason.DECODER_CRASHED,
                "the worker this stream was decoding in has ended (a crash, or a decode past its time limit): the decoder's next stream starts a new one"));
    }

    /** Takes {@code n} bytes of the budget for unread stream input, if they fit. */
    private boolean reserve(long n) {
        while (true) {
            long now = unread.get();
            if (now + n > budget) return false;
            if (unread.compareAndSet(now, now + n)) return true;
        }
    }

    /**
     * A stream's input, fed chunk by chunk: reads wait for the next one, and that wait isn't decoding time. Each chunk
     * holds its bytes of the budget for unread input until it has been read whole, or the stream is done with
     * ({@link #discard}).
     */
    private final class Chunks implements Decoding.Source {
        private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
        private int at;            // in the first chunk
        private boolean ended, discarded;
        private long held;         // bytes of the budget the chunks hold

        /** Queues {@code b} for the decoder: false, and nothing queued, when it doesn't fit the budget. */
        synchronized boolean add(byte[] b) {
            if (b.length == 0 || discarded) return true;   // a stream whose decoding has ended reads no more
            if (!reserve(b.length)) return false;
            chunks.add(b);
            held += b.length;
            notifyAll();
            return true;
        }

        synchronized void end() { ended = true; notifyAll(); }

        /** No more is read: what is queued is dropped, and its bytes go back to the budget. */
        synchronized void discard() {
            ended = discarded = true;
            chunks.clear();
            at = 0;
            unread.addAndGet(-held);
            held = 0;
            notifyAll();
        }

        @Override public synchronized int read(MemorySegment buf, int size, Decoding d) {
            if (chunks.isEmpty() && !ended) {
                d.waiting(true);
                try {
                    while (chunks.isEmpty() && !ended && !d.cancelled) wait(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                } finally {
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
                unread.addAndGet(-c.length);
            }
            return n;
        }
    }

    /** One stream: its input, the thread that decodes it, and the PCM waiting for a pull. */
    private final class Session {
        final Decoding.Limits limits;
        final Chunks input = new Chunks();
        final ArrayDeque<float[]> output = new ArrayDeque<>();   // guarded by this
        long backlog;                                            // floats in output, guarded by this
        long fed;
        AudioInfo info;
        boolean infoSent;
        int outRate, outChannels;
        Decoding.Failure failure;
        boolean ended;
        Decoding decoding;
        Thread thread;

        Session(Decoding.Limits limits) { this.limits = limits; }

        void start() {
            thread = Thread.ofPlatform().name("fornax-av-stream").daemon(true).start(this::decode);
        }

        private void decode() {
            Decoding.Failure f = null;
            try (Decoding d = new Decoding(shim, limits, input)) {
                synchronized (this) { decoding = d; }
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

        private synchronized void offer(Decoding d, AudioInfo i, float[] block) {
            if (info == null) { info = i; outRate = d.outRate; outChannels = d.outChannels; }
            output.add(block);
            backlog += block.length;
            notifyAll();
            if (backlog * Float.BYTES <= BACKLOG) return;
            d.waiting(true);   // the caller isn't pulling: decoding waits for room, and that isn't decoding time
            try {
                while (backlog * Float.BYTES > BACKLOG && !d.cancelled) wait(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                d.waiting(false);
            }
        }

        /**
         * Queues a chunk. Past the stream's own input limit the stream fails; past the worker's budget for unread input
         * only this feed is refused (BACKLOGGED, nothing of it taken), and the stream goes on.
         */
        synchronized byte[] feed(byte[] chunk) {
            if (failure != null) return told();
            if (fed + chunk.length > limits.maxInputBytes()) {
                failure = new Decoding.Failure(AvException.Reason.TOO_LARGE, "the stream is over its limit of " + limits.maxInputBytes() + " bytes");
                return told();
            }
            if (chunk.length > budget) return failed(new Decoding.Failure(AvException.Reason.BACKLOGGED, tooBigForBudget(chunk.length, budget)));
            if (!input.add(chunk)) return failed(new Decoding.Failure(AvException.Reason.BACKLOGGED, backlogged(budget)));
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

        /** Stops decoding, and drops the stream with what it holds: its input goes back to the budget at once. */
        synchronized void forget() {
            cancel();
            input.discard();
            sessions.values().remove(this);
        }

        /** The input's end: everything left, as events, once decoding is done. */
        byte[] finish(Consumer<byte[]> events) {
            input.end();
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
                    backlog -= block.length;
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
