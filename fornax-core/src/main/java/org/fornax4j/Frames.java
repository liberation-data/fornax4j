package org.fornax4j;

import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * The worker protocol: length-prefixed frames over a Unix domain socket, with payloads above a threshold passed
 * through shared memory (memory-mapped files on {@code /dev/shm} where there is one) instead of through the socket.
 *
 * <p>Shared memory comes in <b>slots</b>: a few files per sender, each mapped once by each side and reused, so a
 * transfer is one copy in and one copy out, with no file to create and no fresh pages to fault in. A slot's first int
 * says whether it is free (0) or holds a payload not yet read (1): the sender claims a free one with a
 * compare-and-set, and the receiver frees it once it has copied the payload out. With every slot busy, or a payload
 * bigger than {@link #SLOT_MAX}, the sender writes a file for that payload alone, which the receiver deletes.
 *
 * <p>A frame: {@code int length, byte type, long id, long ref, string name, payload}, where a payload is
 * {@code int 0, int n, n bytes} inline, {@code int 1, string file, int n} in a slot, or {@code int 2, string file, int n}
 * in a file of its own.
 */
final class Frames {
    // parent to worker
    static final byte OPEN = 1, CALL = 2, CANCEL = 3, FREE = 4, PING = 5;
    // worker to parent
    static final byte RESULT = 11, ERROR = 12, EVENT = 13, PONG = 14;

    /** The prefix of the shared files a worker writes (its {@link Writer}'s); the parent's are "p". */
    static final String WORKER_FILES = "w";
    static final int MAX_FRAME = 64 << 20;  // inline frames only; a bigger payload goes through shared memory
    static final long SLOT_MAX = 256L << 20;
    static final int MAX_SLOTS = 4;
    private static final int INLINE = 0, SLOT = 1, ONE_OFF = 2;
    private static final long HEADER = 64;  // the state int, padded to a cache line
    private static final VarHandle STATE = JAVA_INT.varHandle();
    private static final byte[] EMPTY = new byte[0];
    /** Payloads this JVM has sent through shared memory: for tests. */
    static final AtomicLong SHARED_PAYLOADS = new AtomicLong();

    /**
     * @param id the call (or open) it belongs to. @param ref the instance: for OPEN, CALL and FREE, and for the events
     * and answer of each (0 for a ping's), which the parent drops when it isn't the instance the call went to.
     */
    record Frame(byte type, long id, long ref, String name, byte[] payload) {}

    /** A frame as read from the socket: its payload inline, or where in shared memory it is (a slot, or a file). */
    record Head(byte type, long id, long ref, String name, byte[] inline, boolean slot, String file, int size) {
        /** Whether its payload is in shared memory, to be copied out. */
        boolean shared() { return inline == null; }
    }

    /** A shared file, mapped. */
    private record Mapped(String name, FileChannel channel, Arena arena, MemorySegment segment) {
        static Mapped open(Path dir, String name, long size, boolean create) throws IOException {
            FileChannel fc = create
                    ? FileChannel.open(dir.resolve(name), StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE)
                    : FileChannel.open(dir.resolve(name), StandardOpenOption.READ, StandardOpenOption.WRITE);
            Arena arena = Arena.ofShared();
            try {
                long n = create ? size : fc.size();
                if (n > SLOT_MAX) throw new Malformed(name + " has " + n + " bytes, more than a slot's " + SLOT_MAX);
                return new Mapped(name, fc, arena, fc.map(FileChannel.MapMode.READ_WRITE, 0, n, arena));
            } catch (IOException | RuntimeException e) {   // an interrupt, say, closes the channel as it maps
                arena.close();
                fc.close();
                if (create) try { Files.deleteIfExists(dir.resolve(name)); } catch (IOException d) { e.addSuppressed(d); }
                throw e;
            }
        }

        void close() {
            try { arena.close(); } catch (RuntimeException ignored) { /* still in use as the process goes */ }
            try { channel.close(); } catch (IOException ignored) {}
        }
    }

    /** Sends frames on one channel; safe from any thread. */
    static final class Writer implements AutoCloseable {
        private final SocketChannel channel;
        private final Path sharedDir;
        private final int threshold;
        private final String prefix;
        private final AtomicLong files = new AtomicLong();
        private final java.util.concurrent.locks.ReentrantLock sending = new java.util.concurrent.locks.ReentrantLock();
        private final List<Mapped> slots = new ArrayList<>();  // guarded by itself
        private boolean closed;                                  // guarded by slots
        private int oneOffs;                                     // one-off files being written; guarded by slots

        Writer(SocketChannel channel, Path sharedDir, int threshold, String prefix) {
            this.channel = channel; this.sharedDir = sharedDir; this.threshold = threshold; this.prefix = prefix;
        }

        /**
         * Sends a frame, waiting for any other sender on this channel. Not for a thread that may be interrupted: the
         * channel of an interrupted write is closed, and with it the connection of everyone else who uses it.
         */
        void send(byte type, long id, long ref, String name, byte[] payload) throws IOException {
            write(prepare(type, id, ref, name, payload));
        }

        /** For tests: runs once a big payload is in shared memory, before the frame around it is made. */
        volatile Runnable afterShared = () -> {};

        /** The frame, its payload in shared memory if it is a big one. A failure here has sent nothing. */
        ByteBuffer[] prepare(byte type, long id, long ref, String name, byte[] payload) throws IOException {
            if (payload == null) payload = EMPTY;
            Wire.Out head = new Wire.Out();
            head.integer(type).longValue(id).longValue(ref).string(name == null ? "" : name);
            if (payload.length <= threshold) {
                head.integer(INLINE).integer(payload.length);
                return frame(head, ByteBuffer.wrap(payload));
            }
            // Until the frame is made, the payload's shared memory is this sender's: a failure gives it back, as nothing
            // was sent and nobody will read it (a full /dev/shm faults as it is written; or the heap runs out). Else a
            // slot would stay busy for good, or a one-off file be left behind.
            Mapped slot = claim(payload.length);
            String file = slot != null ? slot.name() : startOneOff();
            try {
                if (slot != null) {
                    MemorySegment.copy(payload, 0, slot.segment(), JAVA_BYTE, HEADER, payload.length);
                    afterShared.run();
                } else {
                    try {
                        writeShared(sharedDir.resolve(file), payload);
                        afterShared.run();
                    } finally {
                        endOneOff();
                    }
                }
                head.integer(slot != null ? SLOT : ONE_OFF).string(file).integer(payload.length);
                ByteBuffer[] frame = frame(head, ByteBuffer.allocate(0));
                SHARED_PAYLOADS.incrementAndGet();
                return frame;
            } catch (Throwable t) {
                try {
                    if (slot != null) STATE.setVolatile(slot.segment(), 0L, 0);
                    else Files.deleteIfExists(sharedDir.resolve(file));
                } catch (Throwable u) {   // a slot unmapped by close() meanwhile, say: the first failure is the one to tell
                    t.addSuppressed(u);
                }
                throw t;
            }
        }

        /**
         * A name for a one-off file this sender is about to write, counted until {@link #endOneOff}: so that close() can
         * wait for it, and no such file is made once the writer is closed (and its folder, perhaps, deleted).
         */
        private String startOneOff() throws IOException {
            synchronized (slots) {
                if (closed) throw new IOException("closed");
                oneOffs++;
                return prefix + "x" + files.incrementAndGet();
            }
        }

        /** The one-off file is written (or not): if the writer was closed meanwhile, it isn't to be sent. */
        private void endOneOff() throws IOException {
            synchronized (slots) {
                oneOffs--;
                slots.notifyAll();
                if (closed) throw new IOException("closed");
            }
        }

        private static ByteBuffer[] frame(Wire.Out head, ByteBuffer body) {
            byte[] h = head.toBytes();
            return new ByteBuffer[] {ByteBuffer.allocate(4 + h.length).putInt(h.length + body.remaining()).put(h).flip(), body};
        }

        void write(ByteBuffer[] frame) throws IOException {
            sending.lock();
            try {
                while (frame[0].hasRemaining() || frame[1].hasRemaining()) channel.write(frame);
            } finally {
                sending.unlock();
            }
        }

        void error(long id, long ref, Throwable t) throws IOException { send(ERROR, id, ref, null, encodeError(t)); }

        /** A free slot that fits, marked busy: an existing one, a new one, or a bigger one in place of a small free one. */
        private Mapped claim(int length) throws IOException {
            long need = HEADER + length;
            if (need > SLOT_MAX) return null;
            synchronized (slots) {
                if (closed) throw new IOException("closed");
                Mapped small = null;
                for (Mapped m : slots) {
                    if (m.segment().byteSize() < need && small != null) continue;
                    if ((boolean) STATE.compareAndSet(m.segment(), 0L, 0, 1)) {
                        if (m.segment().byteSize() >= need) {
                            if (small != null) STATE.setVolatile(small.segment(), 0L, 0);
                            return m;
                        }
                        small = m;  // free but too small: replaced below unless a big enough one turns up
                    }
                }
                if (small == null && slots.size() >= MAX_SLOTS) return null;
                if (small != null) {
                    slots.remove(small);
                    small.close();
                    Files.deleteIfExists(sharedDir.resolve(small.name()));
                }
                long size = Math.min(SLOT_MAX, Math.max(1L << 20, Long.highestOneBit(need - 1) << 1));
                Mapped m = Mapped.open(sharedDir, prefix + files.incrementAndGet(), size, true);
                STATE.setVolatile(m.segment(), 0L, 1);
                slots.add(m);
                return m;
            }
        }

        /**
         * Unmaps and deletes the slots, and waits a little for one-off files being written, which their senders then delete:
         * so that what deletes the shared folder after this finds none being made in it.
         */
        @Override public void close() {
            synchronized (slots) {
                closed = true;
                for (Mapped m : slots) {
                    m.close();
                    try { Files.deleteIfExists(sharedDir.resolve(m.name())); } catch (IOException ignored) {}
                }
                slots.clear();
                long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);   // a stuck file system: give up
                try {
                    for (long left; oneOffs > 0 && (left = end - System.nanoTime()) > 0; )
                        slots.wait(Math.max(1, left / 1_000_000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** What the other side sent breaks the protocol (a length, a name, a shared file's size): the channel can't go on. */
    static final class Malformed extends IOException {
        private static final long serialVersionUID = 1L;

        Malformed(String message) { super(message); }

        Malformed(String message, Throwable cause) { super(message, cause); }
    }

    /**
     * A payload over the reader's limit, which it didn't copy (nor map, past a slot): the frame itself was read whole, so
     * the channel goes on, and the payload's file of its own, if it had one, is deleted.
     */
    static final class TooLarge extends IOException {
        private static final long serialVersionUID = 1L;

        TooLarge(String message) { super(message); }
    }

    /** Reads frames from one channel, on one thread (or heads on one and payloads on another), keeping the sender's slots mapped. */
    static final class Reader implements AutoCloseable {
        private final SocketChannel channel;
        private final Path sharedDir;
        private final int maxPayload;
        private final String peer;
        private final Map<String, Mapped> mapped = new LinkedHashMap<>(16, 0.75f, true);
        private final ByteBuffer length = ByteBuffer.allocate(4);

        Reader(SocketChannel channel, Path sharedDir) { this(channel, sharedDir, Integer.MAX_VALUE, null); }

        /**
         * @param maxPayload the most bytes a payload may have, inline or in shared memory: a bigger one is {@link TooLarge}
         * @param peer       the prefix of the other side's shared files ({@link Writer}'s), the only ones it reads; null for any
         */
        Reader(SocketChannel channel, Path sharedDir, int maxPayload, String peer) {
            this.channel = channel; this.sharedDir = sharedDir; this.maxPayload = maxPayload; this.peer = peer;
        }

        /** The next frame, blocking; EOFException when the other side has closed. */
        Frame read() throws IOException {
            Head h = readHead();
            return new Frame(h.type(), h.id(), h.ref(), h.name(), payload(h));
        }

        /**
         * The next frame but for a payload in shared memory, which {@link #payload} copies out: so that what reads the
         * socket needn't wait for a big copy. The heads may be read on one thread and the payloads copied on another,
         * one at a time and in order: the slots' mappings are the copier's alone.
         */
        Head readHead() throws IOException {
            length.clear();
            readFully(length);
            int n = length.flip().getInt();
            if (n < 0 || n > MAX_FRAME) throw new Malformed("bad frame length " + n);
            ByteBuffer body = ByteBuffer.allocate(n);
            readFully(body);
            try {
                return decode(body.array(), n);
            } catch (RuntimeException e) {  // truncated, or a length that doesn't fit: the connection is unusable
                throw new Malformed("bad frame: " + e, e);
            }
        }

        /**
         * A head's payload: in it, or copied out of shared memory (freeing the slot). One over the limit, by the size
         * its head says or, for a file of its own, by the file's, is {@link TooLarge}: nothing of it is copied, its slot
         * is freed and its file deleted.
         */
        byte[] payload(Head h) throws IOException {
            if (h.inline() != null) {
                if (h.size() > maxPayload) throw tooLarge(h.size());
                return h.inline();
            }
            if (h.slot()) {
                if (h.size() > maxPayload) {
                    free(slot(h.file(), 0));
                    throw tooLarge(h.size());
                }
                return fromSlot(h.file(), h.size());
            }
            return readShared(sharedDir.resolve(h.file()), h.size(), maxPayload);
        }

        private TooLarge tooLarge(long size) {
            return new TooLarge("a payload of " + size + " bytes, more than the limit of " + maxPayload);
        }

        private Head decode(byte[] bytes, int n) throws IOException {
            Wire.In in = new Wire.In(bytes);
            byte type = (byte) in.integer();
            long id = in.longValue(), ref = in.longValue();
            String name = in.string();
            int kind = in.integer();
            if (kind == INLINE) {
                int size = in.integer();
                if (size < 0 || size > n) throw new Malformed("bad payload length " + size);
                byte[] payload = new byte[size];
                System.arraycopy(bytes, n - size, payload, 0, size);
                return new Head(type, id, ref, name, payload, false, null, size);
            }
            String file = in.string();
            int size = in.integer();
            if (size < 0) throw new Malformed("bad payload length " + size);
            if (file == null || file.isEmpty() || file.contains("/") || file.contains("\\") || file.startsWith(".")
                    || peer != null && !file.startsWith(peer))
                throw new Malformed("bad shared file " + file);
            return new Head(type, id, ref, name, null, kind == SLOT, file, size);
        }

        private byte[] fromSlot(String file, int size) throws IOException {
            Mapped m = slot(file, size);
            if (m.segment().byteSize() < HEADER + size) throw new Malformed(file + " is smaller than " + size + " bytes");
            byte[] out = m.segment().asSlice(HEADER, size).toArray(JAVA_BYTE);
            free(m);
            return out;
        }

        private static void free(Mapped slot) { STATE.setVolatile(slot.segment(), 0L, 0); }

        /** The slot, mapped (again, if it has grown to hold {@code size} bytes): no bigger than {@link #SLOT_MAX}. */
        private Mapped slot(String file, int size) throws IOException {
            Mapped m = mapped.get(file);
            if (m == null || m.segment().byteSize() < HEADER + size) {
                if (m != null) m.close();
                m = Mapped.open(sharedDir, file, 0, false);
                mapped.put(file, m);
                if (mapped.size() > 2 * MAX_SLOTS) {  // slots the sender has since replaced with bigger ones
                    Iterator<Mapped> eldest = mapped.values().iterator();
                    eldest.next().close();
                    eldest.remove();
                }
            }
            return m;
        }

        private void readFully(ByteBuffer buf) throws IOException {
            while (buf.hasRemaining()) if (channel.read(buf) < 0) throw new EOFException();
        }

        @Override public void close() {
            mapped.values().forEach(Mapped::close);
            mapped.clear();
        }
    }

    /** A payload in a file of its own. */
    static void writeShared(Path file, byte[] payload) throws IOException {
        try (FileChannel fc = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE);
             Arena arena = Arena.ofConfined()) {
            MemorySegment m = fc.map(FileChannel.MapMode.READ_WRITE, 0, payload.length, arena);
            MemorySegment.copy(payload, 0, m, JAVA_BYTE, 0, payload.length);
        } catch (Throwable e) {
            Files.deleteIfExists(file);
            throw e;
        }
    }

    /**
     * Reads a payload from a file of its own, and deletes the file. Past {@code max} bytes, by the size its frame says or
     * by the file's own, it is {@link TooLarge}, and nothing of it is mapped.
     */
    static byte[] readShared(Path file, int size, int max) throws IOException {
        try {
            if (size > max) throw new TooLarge("a payload of " + size + " bytes, more than the limit of " + max);
            try (FileChannel fc = FileChannel.open(file, StandardOpenOption.READ); Arena arena = Arena.ofConfined()) {
                long actual = fc.size();
                if (actual > max) throw new TooLarge("a payload in a file of " + actual + " bytes, more than the limit of " + max);
                if (actual < size) throw new Malformed(file + " has " + actual + " bytes, expected " + size);
                MemorySegment m = fc.map(FileChannel.MapMode.READ_ONLY, 0, size, arena);
                return m.toArray(JAVA_BYTE);
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }

    // ---- exceptions across the boundary: class, message, stack, and causes ----

    static byte[] encodeError(Throwable t) {
        Wire.Out out = new Wire.Out();
        int depth = 0;
        for (Throwable c = t; c != null && depth < 8; c = c.getCause() == c ? null : c.getCause()) depth++;
        out.integer(depth);
        Throwable c = t;
        for (int i = 0; i < depth; i++, c = c.getCause()) {
            out.string(c.getClass().getName()).string(c.getMessage());
            StackTraceElement[] st = c.getStackTrace();
            out.integer(st.length);
            for (StackTraceElement e : st)
                out.string(e.getClassName()).string(e.getMethodName()).string(e.getFileName()).integer(e.getLineNumber());
        }
        return out.toBytes();
    }

    /** The most causes rebuilt from a worker's error: the worker sends 8 at most. */
    static final int MAX_CAUSES = 16;
    /** The most stack frames kept of each, as many as the JVM records by default. */
    static final int MAX_STACK = 1024;
    /** The most bytes of a message kept: the rest is cut, and the message says so. */
    static final int MAX_MESSAGE = 64 << 10;
    /** The most bytes kept of a class's, a method's or a file's name. */
    static final int MAX_NAME = 1024;
    static final String CUT = " ... (cut: it was longer)";

    /**
     * The exceptions a worker's is rebuilt as, by class name, each from its message and its cause, rebuilt first: the
     * JDK's common unchecked ones, Fornax's own, the checked ones and errors that come as causes, and those an engine
     * module adds ({@link Worker#rebuilds}). No other class is looked up, loaded or made here.
     */
    private static final Map<String, BiFunction<String, Throwable, ? extends Throwable>> REBUILT = new ConcurrentHashMap<>();

    static {
        // the JDK's common unchecked exceptions
        rebuilds(RuntimeException.class, RuntimeException::new);
        rebuilds(IllegalArgumentException.class, IllegalArgumentException::new);
        rebuilds(IllegalStateException.class, IllegalStateException::new);
        rebuilds(UnsupportedOperationException.class, UnsupportedOperationException::new);
        rebuilds(NullPointerException.class, NullPointerException::new);
        rebuilds(IndexOutOfBoundsException.class, IndexOutOfBoundsException::new);
        rebuilds(ArrayIndexOutOfBoundsException.class, ArrayIndexOutOfBoundsException::new);
        rebuilds(StringIndexOutOfBoundsException.class, StringIndexOutOfBoundsException::new);
        rebuilds(NegativeArraySizeException.class, NegativeArraySizeException::new);
        rebuilds(ArrayStoreException.class, ArrayStoreException::new);
        rebuilds(ArithmeticException.class, ArithmeticException::new);
        rebuilds(ClassCastException.class, ClassCastException::new);
        rebuilds(NumberFormatException.class, NumberFormatException::new);
        rebuilds(IllegalMonitorStateException.class, IllegalMonitorStateException::new);
        rebuilds(SecurityException.class, SecurityException::new);
        rebuilds(java.util.NoSuchElementException.class, java.util.NoSuchElementException::new);
        rebuilds(java.util.ConcurrentModificationException.class, java.util.ConcurrentModificationException::new);
        rebuilds(java.util.concurrent.CancellationException.class, java.util.concurrent.CancellationException::new);
        rebuilds(java.util.concurrent.RejectedExecutionException.class, java.util.concurrent.RejectedExecutionException::new);
        rebuilds(java.time.DateTimeException.class, java.time.DateTimeException::new);
        rebuildsWithCause(UncheckedIOException.class, (msg, cause) -> new UncheckedIOException(msg,
                cause instanceof IOException io ? io : cause == null ? new IOException(msg) : new IOException(cause.getMessage(), cause)));
        // Fornax's own
        rebuilds(ModelFailedException.class, ModelFailedException::new);
        rebuilds(org.fornax4j.api.ModelFailedException.class, org.fornax4j.api.ModelFailedException::new);
        rebuilds(ContextFullException.class, ContextFullException::new);
        rebuilds(org.fornax4j.api.ContextFullException.class, org.fornax4j.api.ContextFullException::new);
        rebuilds(NotEnoughMemoryException.class, NotEnoughMemoryException::new);
        rebuilds(ModelTooLargeException.class, ModelTooLargeException::new);
        rebuilds(UnknownModelException.class, UnknownModelException::new);
        rebuilds(org.fornax4j.api.UnknownModelException.class, org.fornax4j.api.UnknownModelException::new);
        rebuilds(org.fornax4j.api.ModelRefusedException.class, org.fornax4j.api.ModelRefusedException::new);
        rebuilds(StreamOverflowException.class, StreamOverflowException::new);
        // causes: checked exceptions and errors
        rebuilds(Exception.class, Exception::new);
        rebuilds(java.io.IOException.class, java.io.IOException::new);
        rebuilds(EOFException.class, EOFException::new);
        rebuilds(java.io.FileNotFoundException.class, java.io.FileNotFoundException::new);
        rebuilds(java.nio.file.NoSuchFileException.class, java.nio.file.NoSuchFileException::new);
        rebuilds(java.nio.file.AccessDeniedException.class, java.nio.file.AccessDeniedException::new);
        rebuilds(java.nio.file.FileAlreadyExistsException.class, java.nio.file.FileAlreadyExistsException::new);
        rebuilds(java.util.concurrent.TimeoutException.class, java.util.concurrent.TimeoutException::new);
        rebuilds(InterruptedException.class, InterruptedException::new);
        rebuilds(Error.class, Error::new);
        rebuilds(OutOfMemoryError.class, OutOfMemoryError::new);
        rebuilds(StackOverflowError.class, StackOverflowError::new);
        rebuilds(InternalError.class, InternalError::new);
        rebuilds(LinkageError.class, LinkageError::new);
        rebuilds(UnsatisfiedLinkError.class, UnsatisfiedLinkError::new);
        rebuilds(NoClassDefFoundError.class, NoClassDefFoundError::new);
        rebuilds(ExceptionInInitializerError.class, ExceptionInInitializerError::new);
    }

    /** Has a worker's exception of {@code type} rebuilt here as one, by {@code make}, from its message. */
    static <T extends Throwable> void rebuilds(Class<T> type, Function<String, ? extends T> make) {
        REBUILT.put(type.getName(), (msg, cause) -> make.apply(msg));
    }

    /**
     * Has a worker's exception of {@code type}, one made only with its cause, rebuilt here by {@code make}, from its
     * message and its cause (null where it came with none).
     */
    static <T extends Throwable> void rebuildsWithCause(Class<T> type, BiFunction<String, Throwable, ? extends T> make) {
        REBUILT.put(type.getName(), make);
    }

    /**
     * The worker's exception rebuilt in this JVM: the same class when it is one of {@link #REBUILT}, else a
     * {@link WorkerException} naming it; a listed one at the top that isn't unchecked (an error) is the cause of a
     * WorkerException naming it. It carries the worker's stack trace, and its causes. What the
     * worker sent is bounded here: {@link #MAX_CAUSES} causes, {@link #MAX_STACK} frames each, messages of
     * {@link #MAX_MESSAGE} bytes and names of {@link #MAX_NAME}; past those, or where it can't be read, it is cut short.
     */
    static RuntimeException decodeError(byte[] payload) {
        ByteBuffer in = ByteBuffer.wrap(payload);
        List<String[]> named = new ArrayList<>();   // each cause's class and message, from the top
        List<StackTraceElement[]> stacks = new ArrayList<>();
        boolean cut = false;
        try {
            int depth = in.getInt();
            if (depth < 0) depth = 0;
            if (depth > MAX_CAUSES) cut = true;
            for (int i = 0; i < Math.min(depth, MAX_CAUSES); i++) {
                String cls = text(in, MAX_NAME), msg = text(in, MAX_MESSAGE);
                int frames = in.getInt();
                if (frames < 0) throw new java.nio.BufferUnderflowException();
                StackTraceElement[] st = new StackTraceElement[Math.min(frames, MAX_STACK)];
                for (int j = 0; j < frames; j++) {
                    String c = text(in, MAX_NAME), m = text(in, MAX_NAME), f = text(in, MAX_NAME);
                    int line = in.getInt();
                    if (j < st.length) st[j] = new StackTraceElement(c == null ? "?" : c, m == null ? "?" : m, f, line);
                }
                named.add(new String[] {cls == null ? "?" : cls, msg});
                stacks.add(st);
            }
        } catch (RuntimeException unreadable) {   // short, or a count that doesn't fit: what was read is kept
            cut = true;
        }
        if (named.isEmpty())
            return new RuntimeException(cut ? "the worker reported an error that could not be read" : "the worker reported an error with no detail");
        Throwable top = null;   // rebuilt from the deepest cause up, each made with the one below it
        for (int i = named.size() - 1; i >= 0; i--) {
            Throwable t = rebuild(named.get(i)[0], named.get(i)[1], top);
            if (top != null && t.getCause() == null) {
                try { t.initCause(top); } catch (IllegalStateException alreadySet) { /* keep its own */ }
            }
            t.setStackTrace(stacks.get(i));
            top = t;
        }
        if (top instanceof RuntimeException r) return r;
        WorkerException w = new WorkerException(top.getClass().getName(), top.getMessage());   // an error, say a library that didn't load
        w.initCause(top);
        w.setStackTrace(top.getStackTrace());
        return w;
    }

    /** A string as {@link Wire.Out#string} writes it, cut to its first {@code max} bytes: the rest is skipped, not decoded. */
    private static String text(ByteBuffer in, int max) {
        int n = in.getInt();
        if (n < 0) return null;
        if (n > in.remaining()) throw new java.nio.BufferUnderflowException();
        String s = new String(in.array(), in.arrayOffset() + in.position(), Math.min(n, max), StandardCharsets.UTF_8);
        in.position(in.position() + n);
        return n > max ? s + CUT : s;
    }

    private static Throwable rebuild(String cls, String msg, Throwable cause) {
        BiFunction<String, Throwable, ? extends Throwable> make = REBUILT.get(cls);
        if (make != null) {
            try {
                return make.apply(msg, cause);
            } catch (RuntimeException ignored) {
                // it can't be made from this message: named instead
            }
        }
        return new WorkerException(cls, msg);
    }

    private Frames() {}
}
