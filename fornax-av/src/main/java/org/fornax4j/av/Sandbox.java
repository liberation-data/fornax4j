package org.fornax4j.av;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The worker's confinement, once, after its JVM and libraries are loaded and before it reads its first input
 * ({@link Confinement}). It runs on Linux only ({@link AudioDecoder#refusal}). The worker is confined already, from its JVM's first
 * instruction, by {@code fornax-av-sandbox} ({@link SandboxLauncher}): Landlock and a system-call filter. Here it checks
 * that it is, and refuses to decode if not. Runs in the worker, but for {@link #unconfined}, which the application's
 * process runs before it starts one.
 */
final class Sandbox {
    private static final System.Logger LOG = System.getLogger("org.fornax4j.av");
    private static String applied;   // what was done, once per process

    private Sandbox() {}

    /** What the worker did to confine itself: for messages and tests. */
    static synchronized String applied() { return applied; }

    /**
     * @param abi        on Linux, the Landlock ABI fornax-av-sandbox confined the worker at; -1 when it wasn't started
     *                   through it (then {@code unconfined} says why)
     * @param unconfined why the worker isn't confined, on Linux; empty when it is
     */
    static synchronized void apply(Shim shim, Confinement c, int abi, String unconfined) {
        if (applied != null) return;
        // what AudioDecoder refuses before it starts a worker, refused here too: nothing decodes unconfined elsewhere
        String refused = AudioDecoder.refusal(System.getProperty("os.name"));
        if (refused != null) throw new IllegalStateException(refused);
        if (!AudioDecoder.NO_PROCESSES.equals("jdk.lang.Process.launchMechanism=" + System.getProperty("jdk.lang.Process.launchMechanism")))
            throw new IllegalStateException("fornax-av's worker wasn't started with its guard against starting processes (-D" + AudioDecoder.NO_PROCESSES + ")");
        try {
            int r = (int) shim.limitMemory.invokeExact(c.maxAllocation(), c.nativeMemory());
            if (r != 0) throw new IllegalStateException("fornax-av's worker could not limit its memory: " + shim.lastError());
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
        applied = abi >= 4 ? landlocked(abi) : checkedUnconfined(c, unconfined);
    }

    /** The worker was started confined: it checks that it is, from the inside, and refuses to go on if it isn't. */
    private static String landlocked(int abi) {
        String loose = looseEnds();
        if (loose != null) throw new IllegalStateException("fornax-av's worker was started through " + SandboxLauncher.PROGRAM
                + " to be confined by Landlock and a system-call filter, but isn't: " + loose + ". It refuses to decode.");
        return "Landlock ABI " + abi + " and a system-call filter, every thread, from the JVM's start (" + SandboxLauncher.PROGRAM + ")";
    }

    static final int AF_UNIX = 1, AF_INET = 2, AF_INET6 = 10, AF_NETLINK = 16, SOCK_STREAM = 1, SOCK_DGRAM = 2, EPERM = 1;

    /**
     * What a confined worker can do and mustn't, or null: listing / (no rule allows reading it, Landlock), and making a
     * socket of any kind, local or network (the system-call filter denies them with EPERM). A pair of Unix stream
     * sockets it may make, as Java does as it starts (they reach nothing but each other); a pair of any other kind not.
     */
    static String looseEnds() {
        try (var s = Files.newDirectoryStream(Path.of("/"))) {
            return "it can list / (" + s.iterator().hasNext() + ")";
        } catch (AccessDeniedException expected) {
            // confined
        } catch (IOException e) {
            return "listing / failed otherwise than denied (" + e + ")";
        }
        int[][] kinds = {{AF_UNIX, SOCK_STREAM}, {AF_UNIX, SOCK_DGRAM}, {AF_INET, SOCK_STREAM}, {AF_INET, SOCK_DGRAM}, {AF_INET6, SOCK_STREAM}, {AF_NETLINK, SOCK_DGRAM}};
        for (int[] k : kinds) {
            int errno = socket(k[0], k[1]);
            if (errno != EPERM) return "making a socket (family " + k[0] + ", type " + k[1] + ") " + (errno == 0 ? "works" : "failed with errno " + errno + ", not EPERM");
        }
        int errno = socketpair(SOCK_DGRAM);
        return errno == EPERM ? null : "making a pair of Unix datagram sockets " + (errno == 0 ? "works" : "failed with errno " + errno + ", not EPERM");
    }

    private static final Linker LINKER = Linker.nativeLinker();
    private static final StructLayout CALL_STATE = Linker.Option.captureStateLayout();
    private static final VarHandle ERRNO = CALL_STATE.varHandle(MemoryLayout.PathElement.groupElement("errno"));

    /** The C library's {@code name}, returning an int: its result, or minus its errno when it fails (returns less than 0). */
    static int libc(String name, FunctionDescriptor d, Object... args) {
        MethodHandle h = LINKER.downcallHandle(LINKER.defaultLookup().find(name).orElseThrow(), d, Linker.Option.captureCallState("errno"));
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment state = arena.allocate(CALL_STATE);
            Object[] all = new Object[args.length + 1];
            all[0] = state;
            System.arraycopy(args, 0, all, 1, args.length);
            int r = (int) h.invokeWithArguments(all);
            return r < 0 ? -(int) ERRNO.get(state, 0L) : r;
        } catch (Throwable t) {
            throw new IllegalStateException("could not call " + name, t);
        }
    }

    /** socket(family, type, 0): 0 if it made one (closed again), else its errno. */
    static int socket(int family, int type) {
        int fd = libc("socket", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), family, type, 0);
        if (fd < 0) return -fd;
        libc("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT), fd);
        return 0;
    }

    /** socketpair(AF_UNIX, type, 0): 0 if it made them (closed again), else its errno. */
    static int socketpair(int type) { return socketpair(AF_UNIX, type, 0); }

    /** socketpair(family, type, protocol): 0 if it made them (closed again), else its errno. */
    static int socketpair(int family, int type, int protocol) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment fds = arena.allocate(JAVA_INT, 2);
            int r = libc("socketpair", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS), family, type, protocol, fds);
            if (r < 0) return -r;
            for (int i = 0; i < 2; i++) libc("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT), fds.getAtIndex(JAVA_INT, i));
            return 0;
        }
    }

    /** Not started confined: the application's process allowed that (WARN), so the reason is passed on; else refuse. */
    private static String checkedUnconfined(Confinement c, String why) {
        if (c.whenUnconfined() != Confinement.Unconfined.WARN || why.isEmpty())
            throw new IllegalStateException("fornax-av refuses to decode unconfined: its worker wasn't started through " + SandboxLauncher.PROGRAM);
        return "none (" + why + ")";
    }

    /**
     * In the application's process, before it starts a worker that can't be confined, as {@code found} says: refuses
     * (an IllegalStateException), or logs a warning and returns why.
     */
    static String unconfined(boolean warn, SandboxLauncher.Abi found) {
        int abi = found.abi();
        String why = found.why() != null ? found.why() : abi < 0 ? "this kernel has no Landlock" : abi == 0 ? "Landlock is turned off in this kernel"
                : "this kernel's Landlock is ABI " + abi + ", and confining the network needs ABI 4 (Linux 6.7)";
        if (!warn) throw new IllegalStateException("fornax-av refuses to decode unconfined: " + why + ". Its worker is confined by Landlock, "
                + "started through " + SandboxLauncher.PROGRAM + ", which needs Linux 6.7 or later with Landlock on (ABI 4). Open the decoder with "
                + "Confinement.DEFAULT.withWhenUnconfined(Confinement.Unconfined.WARN) to decode without it.");
        LOG.log(System.Logger.Level.WARNING, "fornax-av's worker decodes WITHOUT Landlock: " + why + ". It is a separate process with a small "
                + "heap and memory limits, and nothing more confines it.");
        return why;
    }
}
