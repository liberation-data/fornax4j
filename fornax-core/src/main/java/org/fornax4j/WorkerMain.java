package org.fornax4j;

import org.fornax4j.internal.StdinEnd;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The worker process's main class, which {@link Worker} launches: it connects back to the parent's socket and hosts
 * {@link WorkerService}s. Not for direct use.
 *
 * <p>It exits as soon as its standard input or its socket closes, which is when the parent closes the worker or dies
 * (the OS closes a dead process's pipes and sockets): a worker never outlives its parent. It halts rather than exits,
 * so a native call still running can't hold the process up.
 *
 * <p>Given {@link #INHERITED} in place of the socket's path, it connects nothing: its launcher has connected it, and its
 * standard input is that connection ({@link Worker.Launcher#passesChannel()}). Then the channel's end is the parent's.
 */
public final class WorkerMain {
    private record Hosted(WorkerService service, ModelThread thread) {}

    /** A call the parent made: cancelled marks it whether or not it has started here yet. */
    private static final class Running {
        final long ref;               // the instance it was sent to
        volatile Call call;           // set as it starts
        volatile boolean cancelled;

        Running(long ref) { this.ref = ref; }
    }

    private final SocketChannel channel;
    private final Path sharedDir;
    private final Frames.Writer out;
    private final Map<Long, Hosted> instances = new ConcurrentHashMap<>();
    private final Map<Long, Running> calls = new ConcurrentHashMap<>();

    private WorkerMain(SocketChannel channel, Path sharedDir, int threshold) {
        this.channel = channel;
        this.sharedDir = sharedDir;
        this.out = new Frames.Writer(channel, sharedDir, threshold, Frames.WORKER_FILES);
        serving = this;
    }

    private static volatile WorkerMain serving;

    /** For tests: the writer to the parent, so that a test's service can send frames of its own making. */
    static Frames.Writer writer() { return serving.out; }

    /** For tests: the id the parent gave the call {@code c} is, or -1. */
    static long callId(Call c) {
        for (Map.Entry<Long, Running> e : serving.calls.entrySet()) if (e.getValue().call == c) return e.getKey();
        return -1;
    }

    /** For tests: the ids of the calls running here. */
    static java.util.Set<Long> callIds() { return java.util.Set.copyOf(serving.calls.keySet()); }

    /** For tests: the instance the call {@code id} was sent to, or -1. */
    static long instanceOf(long id) {
        Running r = serving.calls.get(id);
        return r == null ? -1 : r.ref;
    }

    private static volatile Path shared;

    /**
     * In a worker process, the folder its parent made for the payloads they pass each other through shared memory (the
     * worker writes its own big answers there); empty in any other process. A service that confines its worker (fornax-av
     * does, with Landlock) leaves it writable, and can tell from it that it runs in a worker at all.
     */
    public static java.util.Optional<Path> sharedDirectory() { return java.util.Optional.ofNullable(shared); }

    /** In place of the socket's path: the channel to the parent is this process's standard input, connected already. */
    static final String INHERITED = "--inherited-channel";

    /** args: the parent's socket (or {@link #INHERITED}), the shared-memory directory, the shared-memory threshold in bytes. */
    public static void main(String[] args) throws IOException {
        CoreDumps.off("this worker");   // always: FORNAX_CORE_DUMPS is for servers, and a worker isn't given it
        boolean inherited = args[0].equals(INHERITED);
        dirs = inherited ? new Path[]{Path.of(args[1])} : new Path[]{Path.of(args[0]).getParent(), Path.of(args[1])};
        shared = Path.of(args[1]);
        SocketChannel ch;
        if (inherited) {
            // its end, when the parent closes it or dies, is seen by serve(): standard input is the channel, so no watchdog reads it
            if (!(System.inheritedChannel() instanceof SocketChannel c) || !c.isConnected())
                throw new IllegalStateException("this worker was to be given its channel as its standard input, and has none");
            ch = c;
        } else {
            StdinEnd.watch(System.in, "fornax-worker-watchdog", WorkerMain::exit);   // the parent closed us or died
            ch = SocketChannel.open(UnixDomainSocketAddress.of(Path.of(args[0])));
        }
        new WorkerMain(ch, Path.of(args[1]), Integer.parseInt(args[2])).serve();
    }

    /** For tests: how long to wait before each copy of a payload out of shared memory, a copy that takes long. */
    private static final long COPY_IN_DELAY_MS = Long.getLong("fornax.worker.copyInDelayMs", 0);

    /**
     * Reads the parent's frames, answering pings here and handing the rest to one thread, in the order they came: it
     * copies each payload out of shared memory and acts on the frame. So a ping is answered however long a big call's
     * copy takes, and a call's cancel still comes after the call.
     */
    private void serve() {
        java.util.concurrent.LinkedBlockingQueue<Frames.Head> in = new java.util.concurrent.LinkedBlockingQueue<>();
        try {
            Frames.Reader reader = new Frames.Reader(channel, sharedDir);
            Thread.ofPlatform().name("fornax-worker-in").daemon(true).start(() -> handle(reader, in));
            while (true) {
                Frames.Head h = reader.readHead();
                switch (h.type()) {
                    case Frames.PING -> out.send(Frames.PONG, h.id(), 0, null, null);
                    case Frames.OPEN, Frames.CALL, Frames.CANCEL, Frames.FREE -> in.add(h);
                    default -> throw new IOException("unknown frame type " + h.type());
                }
            }
        } catch (Throwable e) {
            // the parent is gone (EOF), sent something we can't read, or a pong couldn't be written: either way the
            // parent must see this worker go, not a worker that has stopped reading
        }
        exit();
    }

    /** Acts on the frames serve() hands over, one at a time, in order. */
    private void handle(Frames.Reader reader, java.util.concurrent.BlockingQueue<Frames.Head> in) {
        try {
            while (true) {
                Frames.Head h = in.take();
                if (h.shared() && COPY_IN_DELAY_MS > 0) Thread.sleep(COPY_IN_DELAY_MS);
                Frames.Frame f = new Frames.Frame(h.type(), h.id(), h.ref(), h.name(), reader.payload(h));
                switch (f.type()) {
                    case Frames.OPEN -> open(f);
                    case Frames.CALL -> call(f);
                    case Frames.CANCEL -> cancel(f.id());
                    default -> free(f);
                }
            }
        } catch (Throwable e) {
            // a payload that can't be read: the connection is unusable, as it is when serve() can't read
        }
        exit();
    }

    private static volatile Path[] dirs = new Path[0];

    /**
     * Halts, after removing the temporary directories (which the parent removes too, unless it died first). Halting
     * skips shutdown hooks and any native call still running; the OS frees the models' memory with the process.
     */
    private static void exit() {
        for (Path d : dirs) {
            if (d == null || !d.getFileName().toString().startsWith("fornax-worker-")) continue;
            try (var s = java.nio.file.Files.walk(d)) {
                for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) java.nio.file.Files.deleteIfExists(p);
            } catch (IOException | RuntimeException ignored) {
                // best effort
            }
        }
        Runtime.getRuntime().halt(0);
    }

    /** Loading a model takes seconds: off the reading thread, so pings are still answered meanwhile. */
    private void open(Frames.Frame f) {
        Thread.ofPlatform().name("fornax-worker-open").stackSize(8L << 20).start(() -> {
            try {
                WorkerService s = create(f.name(), f.payload());
                String name = f.name().substring(f.name().lastIndexOf('.') + 1) + "-" + f.ref();
                int lanes = s.lanes();
                Hosted h = new Hosted(s, lanes > 1 ? new ModelThread(name, lanes, s::close)
                        : new ModelThread(name, s::close, s::cancel, null));
                instances.put(f.ref(), h);
                reply(f.id(), f.ref(), null, null);
            } catch (Throwable t) {
                reply(f.id(), f.ref(), null, t);
            }
        });
    }

    private static WorkerService create(String className, byte[] config) throws Throwable {
        try {
            Class<? extends WorkerService> c = Class.forName(className).asSubclass(WorkerService.class);
            return c.getConstructor(byte[].class).newInstance((Object) config);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private void call(Frames.Frame f) {
        Hosted h = instances.get(f.ref());
        if (h == null) {
            reply(f.id(), f.ref(), null, new IllegalStateException("no instance " + f.ref() + " in this worker"));
            return;
        }
        long id = f.id(), ref = f.ref();
        Running r = new Running(f.ref());
        calls.put(id, r);
        CompletableFuture<byte[]> future = h.thread().submit(c -> {
            r.call = c;
            if (r.cancelled) c.cancel();
            return h.service().call(f.name(), f.payload(), c, item -> {
                try { out.send(Frames.EVENT, id, ref, null, item); }
                catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            });
        });
        future.whenComplete((v, e) -> {
            calls.remove(id);
            reply(id, ref, v, e);
        });
    }

    /**
     * The call stops the way the engine's own cancel stops it (an LLM returns the text so far), as in-process. The
     * parent counts it as running once sent, so one that hasn't started here yet starts already cancelled.
     */
    private void cancel(long id) {
        Running r = calls.get(id);
        if (r == null) return;
        r.cancelled = true;
        Call c = r.call;
        if (c != null) c.cancel();
    }

    private void free(Frames.Frame f) {
        Hosted h = instances.remove(f.ref());
        Thread.ofPlatform().name("fornax-worker-free").start(() -> {
            try {
                if (h != null) h.thread().close();
                reply(f.id(), f.ref(), null, null);
            } catch (Throwable t) {
                reply(f.id(), f.ref(), null, t);
            }
        });
    }

    /** Answers the call (an open, a free) {@code id}, naming {@code ref}, the instance it was for, as its events do. */
    private void reply(long id, long ref, byte[] result, Throwable failure) {
        if (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        try {
            if (failure == null) out.send(Frames.RESULT, id, ref, null, result);
            else out.error(id, ref, failure instanceof CancellationException ? new CancellationException(failure.getMessage()) : failure);
        } catch (IOException e) {
            exit();  // the parent is gone
        } catch (Throwable t) {
            // the reply couldn't be written, e.g. a fault writing a shared-memory slot on a full /dev/shm: say so
            try { out.error(id, ref, t); }
            catch (Throwable u) {
                // nor that: the parent sees the worker die and fails its calls, rather than waiting for this one
                try { channel.close(); } catch (IOException ignored) {}
                exit();
            }
        }
    }
}
