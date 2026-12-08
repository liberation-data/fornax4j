package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Studio's server turns its core dumps off as it starts (an engine's abort() would leave a core holding the prompts, the
 * model and Studio's secret), unless {@code FORNAX_CORE_DUMPS=on}. In a JVM of its own, as the limit is the process's,
 * with every engine a stub. As fornax-cli's CoreDumpsTest: the child's limit is read as it exits, and on macOS that read
 * (getrlimit) is untested here.
 */
@EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "core dump limits are set on Linux and macOS only")
class CoreDumpsTest {
    @TempDir Path tmp;

    /** A child inherits this JVM's limit: when that is off already, the child's can't tell whether it turned them off. */
    @BeforeEach
    void notOffAlready() {
        assumeFalse(off().equals(coreLimit()), "this JVM's core dumps are off already (" + coreLimit() + ")");
    }

    /** What turning core dumps off leaves, from this JVM's limit: 1 on Linux (see CoreDumps), 0 on macOS or under a hard 0. */
    static String off() {
        return System.getProperty("os.name").equals("Linux") && !coreLimit().endsWith(" 0") ? "1 1" : "0 0";
    }

    /** Runs StudioServer's main, and prints this process's core file limit as it exits: "core=soft hard". */
    static final class Limit {
        public static void main(String[] args) throws Exception {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("core=" + coreLimit())));
            StudioServer.main(args);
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

    /** Starts Studio's server in its own JVM, with no models and stub engines, then stops it; its limit as it ended. */
    String limitOf(Map<String, String> env) throws Exception {
        var pb = StudioProcess.of(Limit.class, tmp, env);
        Process p = pb.start();
        StringBuffer out = new StringBuffer();
        CompletableFuture<Void> up = new CompletableFuture<>();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (var r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String l; (l = r.readLine()) != null; ) {
                    out.append(l).append('\n');
                    if (l.contains(StudioProcess.LISTENING)) up.complete(null);
                }
            } catch (Exception ignored) {
                // the process has gone
            }
            up.complete(null);
        });
        try {
            up.get(2, TimeUnit.MINUTES);
            assertTrue(p.isAlive(), out::toString);
            p.toHandle().destroy();   // SIGTERM, so the shutdown hooks run (Limit's among them); Process.destroy would close its output too
            assertTrue(p.waitFor(1, TimeUnit.MINUTES), out::toString);
            assertTrue(reader.join(java.time.Duration.ofMinutes(1)), out::toString);   // the last lines, the limit among them
        } finally {
            p.destroyForcibly();
        }
        String text = out.toString();
        return text.lines().filter(l -> l.startsWith("core=")).map(l -> l.substring(5)).findFirst().orElseThrow(() -> new AssertionError(text));
    }

    @Test
    void studiosServerTurnsItsCoreDumpsOff() throws Exception {
        assertEquals(off(), limitOf(Map.of()));
    }

    @Test
    void studiosServerLeavesTheLimitWithFornaxCoreDumpsOn() throws Exception {
        assertEquals(coreLimit(), limitOf(Map.of("FORNAX_CORE_DUMPS", "on")));
    }
}
