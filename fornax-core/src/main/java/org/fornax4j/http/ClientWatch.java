package org.fornax4j.http;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * Notices that the client of a request in hand has closed its connection, before the reply has a byte to send (#1098):
 * a long prompt being read, a non-streamed chat. The JDK's server gives a handler no way to see its connection's input,
 * and writes only notice a close once the client's reset has come back (the first write after a close still succeeds),
 * so a request's own socket is found once (the descriptor whose local and remote addresses are the exchange's) and then
 * looked at every {@link #intervalMillis}: readable with nothing to read (the client's FIN), or failed (its reset), is a
 * client that has gone. A look is {@code poll} with no wait, then, only when it says readable, a one-byte
 * {@code recv} with MSG_PEEK and MSG_DONTWAIT, which takes nothing off the connection; the JDK's server reads and writes
 * it as before.
 *
 * <p>It can't cut off a live client: a client that reads slowly or just waits sends nothing, so its socket isn't
 * readable, and a full receive window holds the server's writes back without closing anything. Only the end of the
 * client's sending (a FIN) or a reset counts. A client that ends its sending with a half close (shutdown of its writing
 * side) and still waits for the reply would read as gone, as it does to nginx and llama.cpp's server, which look the same
 * way; HTTP/1.1 clients don't do that.
 *
 * <p>On Linux and macOS, where the process's descriptors are listed in {@code /dev/fd}; elsewhere, or if the socket isn't
 * found, it notices nothing, and a streamed reply's writes are left to notice the client has gone, as before.
 *
 * <p>For Fornax's own servers, not an API for applications: it may change in any release.
 */
public final class ClientWatch implements AutoCloseable {
    /** How often each watched connection is looked at (a test shortens it). */
    public static volatile long intervalMillis = 100;

    private static final Native NATIVE = Native.load();
    private static final Set<ClientWatch> WATCHED = ConcurrentHashMap.newKeySet();
    private static final AtomicBoolean TIMER_STARTED = new AtomicBoolean();
    private static ScheduledExecutorService timer;

    private final int fd;
    private final InetSocketAddress local, remote;
    private final Runnable onGone;
    private final AtomicBoolean gone = new AtomicBoolean();

    private ClientWatch(int fd, InetSocketAddress local, InetSocketAddress remote, Runnable onGone) {
        this.fd = fd;
        this.local = local;
        this.remote = remote;
        this.onGone = onGone;
    }

    /**
     * Watches the exchange's connection until closed: onGone runs once, on the watch's own thread, if the client closes
     * it. Never null: where the socket can't be found, a watch that notices nothing.
     */
    public static ClientWatch start(HttpExchange exchange, Runnable onGone) {
        InetSocketAddress local = exchange.getLocalAddress(), remote = exchange.getRemoteAddress();
        int fd = NATIVE == null || local == null || remote == null ? -1 : NATIVE.find(local, remote);
        ClientWatch w = new ClientWatch(fd, local, remote, onGone);
        if (fd >= 0) {
            WATCHED.add(w);
            startTimer();
        }
        return w;
    }

    /** Whether this watch can notice a close: false where the connection's socket wasn't found. */
    public boolean watching() { return fd >= 0; }

    /** Whether the client has been seen to close the connection. */
    public boolean gone() { return gone.get(); }

    /** Stops watching (before the exchange is closed, whose descriptor may then be another connection's). */
    @Override public void close() { WATCHED.remove(this); }

    private void look() {
        if (gone.get() || !WATCHED.contains(this)) return;
        if (NATIVE.closed(fd, local, remote) && gone.compareAndSet(false, true)) {
            WATCHED.remove(this);
            try { onGone.run(); } catch (RuntimeException ignored) { /* the work's own to report */ }
        }
    }

    private static void startTimer() {
        if (!TIMER_STARTED.compareAndSet(false, true)) return;
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "fornax-client-watch");
            t.setDaemon(true);
            return t;
        });
        timer.schedule(ClientWatch::round, intervalMillis, TimeUnit.MILLISECONDS);
    }

    private static void round() {
        try {
            for (ClientWatch w : WATCHED) w.look();
        } finally {
            timer.schedule(ClientWatch::round, Math.max(1, intervalMillis), TimeUnit.MILLISECONDS);
        }
    }

    /** libc's socket calls, through the FFM: null where they aren't (another system, no native access). */
    private record Native(MethodHandle getsockname, MethodHandle getpeername, MethodHandle poll, MethodHandle recv,
                          boolean mac, StructLayout capture, VarHandle errno) {
        static final int POLLIN = 0x1, POLLERR = 0x8, POLLHUP = 0x10, POLLNVAL = 0x20, MSG_PEEK = 0x2, EINTR = 4;

        static Native load() {
            String os = System.getProperty("os.name", "");
            boolean mac = os.startsWith("Mac");
            if (!os.equals("Linux") && !mac) return null;
            try {
                Linker linker = Linker.nativeLinker();
                var lookup = linker.defaultLookup();
                StructLayout capture = Linker.Option.captureStateLayout();
                VarHandle errno = capture.varHandle(MemoryLayout.PathElement.groupElement("errno"));
                Linker.Option withErrno = Linker.Option.captureCallState("errno");
                FunctionDescriptor name = FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS);
                return new Native(
                        linker.downcallHandle(lookup.find("getsockname").orElseThrow(), name),
                        linker.downcallHandle(lookup.find("getpeername").orElseThrow(), name),
                        linker.downcallHandle(lookup.find("poll").orElseThrow(),   // nfds_t: unsigned long, unsigned int on macOS
                                FunctionDescriptor.of(JAVA_INT, ADDRESS, mac ? JAVA_INT : JAVA_LONG, JAVA_INT)),
                        linker.downcallHandle(lookup.find("recv").orElseThrow(),
                                FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT), withErrno),
                        mac, capture, errno);
            } catch (Throwable t) {   // no native access (an application's JVM without it), or no such function
                return null;
            }
        }

        /** The descriptor whose socket is local to remote, or -1. */
        int find(InetSocketAddress local, InetSocketAddress remote) {
            try (Stream<Path> fds = Files.list(Path.of("/dev/fd")); Arena arena = Arena.ofConfined()) {
                for (Path p : (Iterable<Path>) fds::iterator) {
                    int fd;
                    try { fd = Integer.parseInt(p.getFileName().toString()); }
                    catch (NumberFormatException e) { continue; }
                    if (local.equals(address(arena, getsockname, fd)) && remote.equals(address(arena, getpeername, fd))) return fd;
                }
            } catch (IOException | RuntimeException e) {
                return -1;
            }
            return -1;
        }

        /**
         * Whether the connection on fd has been closed by its client: no longer this connection (the descriptor closed,
         * or another's now), its FIN read (readable, nothing to read) or a failure (its reset).
         */
        boolean closed(int fd, InetSocketAddress local, InetSocketAddress remote) {
            try (Arena arena = Arena.ofConfined()) {
                if (!local.equals(address(arena, getsockname, fd)) || !remote.equals(address(arena, getpeername, fd)))
                    return true;
                MemorySegment pfd = arena.allocate(8, 4);   // struct pollfd: int fd, short events, short revents
                pfd.set(JAVA_INT, 0, fd);
                pfd.set(JAVA_SHORT, 4, (short) POLLIN);
                int n = mac ? (int) poll.invokeExact(pfd, 1, 0) : (int) poll.invokeExact(pfd, 1L, 0);
                if (n <= 0) return false;   // nothing to read, or poll interrupted: looked at again next time
                int revents = pfd.get(JAVA_SHORT, 6);
                if ((revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) return true;
                if ((revents & POLLIN) == 0) return false;
                MemorySegment state = arena.allocate(capture), one = arena.allocate(1);
                int dontWait = mac ? 0x80 : 0x40;
                long got = (long) recv.invokeExact(state, fd, one, 1L, MSG_PEEK | dontWait);
                if (got > 0) return false;   // bytes the client sent (a pipelined request): it is there
                if (got == 0) return true;   // its FIN
                int e = (int) errno.get(state, 0L);
                return e != EINTR && e != (mac ? 35 : 11);   // EAGAIN: nothing after all; anything else, a reset
            } catch (Throwable t) {
                return false;
            }
        }

        /** The socket address that call (getsockname, getpeername) gives for fd, or null for none (not a socket). */
        InetSocketAddress address(Arena arena, MethodHandle call, int fd) {
            MemorySegment sa = arena.allocate(128, 8), len = arena.allocate(JAVA_INT);
            len.set(JAVA_INT, 0, 128);
            try {
                if ((int) call.invokeExact(fd, sa, len) != 0) return null;
            } catch (Throwable t) {
                return null;
            }
            // the family: a short on Linux, the second byte on macOS (after the length); AF_INET is 2 on both
            int family = mac ? sa.get(JAVA_BYTE, 1) & 0xff : (sa.get(JAVA_BYTE, 0) & 0xff) | (sa.get(JAVA_BYTE, 1) & 0xff) << 8;
            byte[] addr;
            if (family == 2) addr = new byte[4];
            else if (family == (mac ? 30 : 10)) addr = new byte[16];
            else return null;   // a Unix socket, or no socket
            // sockaddr_in and sockaddr_in6: the family's two bytes (or macOS's length and family), the port (network
            // order), then for in6 the flow info before the address
            int port = ((sa.get(JAVA_BYTE, 2) & 0xff) << 8) | (sa.get(JAVA_BYTE, 3) & 0xff);
            MemorySegment.copy(sa, JAVA_BYTE, addr.length == 4 ? 4 : 8, addr, 0, addr.length);
            try {
                return new InetSocketAddress(InetAddress.getByAddress(addr), port);   // an IPv4-mapped address as IPv4
            } catch (UnknownHostException e) {
                return null;
            }
        }
    }

    @Override public String toString() { return "ClientWatch[" + remote + (fd >= 0 ? "" : ", not found") + "]" + (gone() ? " gone" : ""); }
}
