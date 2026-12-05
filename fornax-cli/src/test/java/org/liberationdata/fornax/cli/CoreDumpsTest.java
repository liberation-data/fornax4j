package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * {@code fornax server} turns its core dumps off as it starts, as an isolation worker does (an engine's abort() would leave
 * a core holding the prompts, the model and the API key); the other commands, run in a user's own terminal, leave the limit
 * as it is, and so does the server with {@code FORNAX_CORE_DUMPS=on}. Each in a JVM of its own: the limit is the process's.
 *
 * <p>The child's limit is read as it exits ({@link Limit}). On macOS that read is getrlimit, untested here: only Linux's
 * (/proc/self/limits) has been run.
 */
@EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "core dump limits are set on Linux and macOS only")
class CoreDumpsTest {
    @TempDir Path tmp;

    /** A child inherits this JVM's limit: when that is off already, the child's can't tell whether it turned them off. */
    @BeforeEach
    void notOffAlready() {
        assumeFalse(off().equals(coreLimit()), "this JVM's core dumps are off already (" + coreLimit() + ")");
    }

    /** Runs another main class, and prints this process's core file limit as it exits: "core=soft hard". */
    static final class Limit {
        public static void main(String[] args) throws Throwable {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("core=" + coreLimit())));
            Class.forName(args[0]).getMethod("main", String[].class).invoke(null, (Object) List.of(args).subList(1, args.length).toArray(String[]::new));
        }
    }

    /** This process's core file limit, soft then hard, "unlimited" for none. */
    static String coreLimit() {
        try {
            if (System.getProperty("os.name").equals("Linux")) {
                String line = Files.readAllLines(Path.of("/proc/self/limits")).stream().filter(l -> l.startsWith("Max core file size")).findFirst().orElseThrow();
                String[] f = line.trim().split(" +");
                return f[4] + " " + f[5];
            }
            // macOS (untested here): getrlimit(RLIMIT_CORE = 4), struct rlimit of two 64-bit values; RLIM_INFINITY is 2^63 - 1
            try (Arena arena = Arena.ofConfined()) {
                Linker linker = Linker.nativeLinker();
                var get = linker.downcallHandle(linker.defaultLookup().find("getrlimit").orElseThrow(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS));
                MemorySegment limit = arena.allocate(JAVA_LONG, 2);
                if ((int) get.invokeExact(4, limit) != 0) throw new IllegalStateException("getrlimit failed");
                long soft = limit.getAtIndex(JAVA_LONG, 0), hard = limit.getAtIndex(JAVA_LONG, 1);
                return (soft == Long.MAX_VALUE ? "unlimited" : soft) + " " + (hard == Long.MAX_VALUE ? "unlimited" : String.valueOf(hard));
            }
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    /** What turning core dumps off leaves, from this JVM's limit: 1 on Linux (see CoreDumps), 0 on macOS or under a hard 0. */
    static String off() {
        return System.getProperty("os.name").equals("Linux") && !coreLimit().endsWith(" 0") ? "1 1" : "0 0";
    }

    /** Runs {@code fornax args} in its own JVM until ready appears in its output (null: until it exits); its limit as it ended. */
    String limitOf(Map<String, String> env, String ready, String... args) throws Exception {
        var pb = ChildJvm.builder(tmp, Limit.class.getName(), Main.class.getName());
        pb.command().addAll(List.of(args));
        pb.environment().putAll(env);
        Process p = pb.start();
        StringBuffer out = new StringBuffer();
        CompletableFuture<Void> up = new CompletableFuture<>();
        Thread reader = ChildJvm.read(p, out, ready, up);
        try {
            up.get(2, TimeUnit.MINUTES);
            if (ready != null) {
                assertTrue(p.isAlive(), out::toString);
                p.toHandle().destroy();   // SIGTERM, so the shutdown hooks run (Limit's among them); Process.destroy would close its output too
            }
            assertTrue(p.waitFor(1, TimeUnit.MINUTES), out::toString);
            assertTrue(reader.join(java.time.Duration.ofMinutes(1)), out::toString);   // the last lines, the limit among them
        } finally {
            p.destroyForcibly();
        }
        String text = out.toString();
        return text.lines().filter(l -> l.startsWith("core=")).map(l -> l.substring(5)).findFirst().orElseThrow(() -> new AssertionError(text));
    }

    static final String SERVING = "serving an OpenAI-compatible API";

    @Test
    void theServerTurnsItsCoreDumpsOff() throws Exception {
        assertEquals(off(), limitOf(Map.of(), SERVING, "server", "--port", "0"));
    }

    @Test
    void theServerLeavesTheLimitWithFornaxCoreDumpsOn() throws Exception {
        assertEquals(coreLimit(), limitOf(Map.of("FORNAX_CORE_DUMPS", "on"), SERVING, "server", "--port", "0"));
    }

    @Test
    void anotherCommandLeavesTheLimit() throws Exception {
        assertEquals(coreLimit(), limitOf(Map.of(), null, "chat", "--help"));
        assertEquals(coreLimit(), limitOf(Map.of(), null, "--version"));
    }
}
