package org.fornax4j;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Turns a process's core dumps off, before it loads any engine: an engine's abort() goes past the JVM's crash handler
 * to the kernel, and the core would hold the model, the prompts and the environment (an API key, a secret). An
 * isolation worker ({@link WorkerMain}) does it always; Fornax's own servers do it in their {@code main()}, through
 * {@link #offForThisServer}.
 *
 * <p>On Linux the limit is 1 byte, and mustn't be made 0: a core piped to a program, as systemd has it, ignores the limit
 * (core(5)), so with 0 that program still runs. 1 is the one value that stops it (the kernel's fs/coredump.c: "RLIMIT_CORE is
 * set to 1, aborting core"), and is too little for a file too. A limit of 0 that is there already can't be raised. On macOS
 * it is 0; elsewhere nothing is done. Soft and hard limit both, so the process can't raise it again, and the programs it
 * starts (Studio's ffmpeg) inherit it: that is intended, as they see what it does.
 *
 * <p>For Fornax's own processes, not an API for applications: it may change in any release.
 */
public final class CoreDumps {
    /**
     * The environment variable that, {@code on}, leaves a server's limit as it is: for someone debugging an engine who wants
     * its core. It doesn't reach an isolation worker, which always turns its own off (and isn't given the variable): the core
     * of an isolated engine needs its model loaded in the server's own process instead.
     */
    static final String KEEP = "FORNAX_CORE_DUMPS";

    private CoreDumps() {}

    /**
     * For a Fornax server's own {@code main()} (the {@code fornax server} command, Fornax Studio's server), before any engine
     * loads: never for a library user's JVM, whose limit is the application's to set. Turns the process's core dumps off
     * (see the class), and its children's, unless the environment has {@code FORNAX_CORE_DUMPS=on}, which leaves the limit
     * as it is, for someone debugging an engine who wants a core (a core then holds what the class says). That is this
     * process's alone: an isolation worker turns its own off all the same, so an engine whose core is wanted must be loaded
     * in this process. On a system other than Linux and macOS nothing is done. A failure is a line on standard error, not
     * an exception: the server runs all the same.
     *
     * @param server what the line on standard error calls the process, as "fornax server"
     */
    public static void offForThisServer(String server) {
        if ("on".equalsIgnoreCase(System.getenv(KEEP))) {
            System.err.println("fornax: " + KEEP + "=on: " + server + " leaves its core dumps as they are; a core holds its prompts, models and environment"
                    + " (an isolation worker's are off all the same)");
            return;
        }
        off(server);
    }

    /** Turns this process's core dumps off (see the class), and says so on standard error if it can't: "fornax: {who} couldn't ...". */
    static void off(String who) {
        String os = System.getProperty("os.name");
        if (!os.equals("Linux") && !os.startsWith("Mac")) return;
        try (Arena arena = Arena.ofConfined()) {
            Linker linker = Linker.nativeLinker();
            FunctionDescriptor f = FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS);
            MethodHandle get = linker.downcallHandle(linker.defaultLookup().find("getrlimit").orElseThrow(), f);
            MethodHandle set = linker.downcallHandle(linker.defaultLookup().find("setrlimit").orElseThrow(), f);
            MemorySegment limit = arena.allocate(JAVA_LONG, 2);   // struct rlimit: rlim_cur, rlim_max
            final int core = 4;                                   // RLIMIT_CORE, on both
            if ((int) get.invokeExact(core, limit) != 0) throw new IllegalStateException("getrlimit failed");
            long most = os.equals("Linux") && limit.getAtIndex(JAVA_LONG, 1) != 0 ? 1 : 0;
            limit.setAtIndex(JAVA_LONG, 0, most);
            limit.setAtIndex(JAVA_LONG, 1, most);
            if ((int) set.invokeExact(core, limit) != 0) throw new IllegalStateException("setrlimit failed");
        } catch (Throwable t) {
            System.err.println("fornax: " + who + " couldn't turn its core dumps off: " + t);
        }
    }
}
