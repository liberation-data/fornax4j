package org.fornax4j.av;

import java.io.File;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.fornax4j.WorkerMain;

/**
 * The worker confining itself, once, after its JVM and libraries are loaded and before it reads its first input
 * ({@link Confinement} says what each OS gets). Runs in the worker only.
 */
final class Sandbox {
    private static final System.Logger LOG = System.getLogger("org.fornax4j.av");
    private static String applied;   // what was done, once per process

    private Sandbox() {}

    /** What the worker did to confine itself: for messages and tests. */
    static synchronized String applied() { return applied; }

    static synchronized void apply(Shim shim, Confinement c) {
        if (applied != null) return;
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        boolean linux = os.contains("linux"), windows = os.contains("win");
        try {
            int r = (int) shim.limitMemory.invokeExact(c.maxAllocation(), linux ? c.nativeMemory() : 0L);
            if (r < 0) throw new IllegalStateException("fornax-av's worker could not limit its memory: " + shim.lastError());
            if (windows) {
                long cap = Runtime.getRuntime().maxMemory() + c.nativeMemory() + (256L << 20);   // the heap, the native allowance, the JVM's own
                if ((int) shim.windowsConfine.invokeExact(cap) != 0)
                    throw new IllegalStateException("fornax-av's worker could not put itself in a job object: " + shim.lastError());
                applied = "a job object: no child processes, " + (cap >> 20) + " MiB of committed memory, no UI access";
            } else if (linux) {
                applied = landlock(shim, c);
            } else {
                applied = "none beyond its own process (macOS has no sandbox a JVM can enter)";
            }
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private static String landlock(Shim shim, Confinement c) throws Throwable {
        int abi = c.pretendNoLandlock() ? -1 : (int) shim.landlockAbi.invokeExact();
        boolean warn = c.whenUnconfined() == Confinement.Unconfined.WARN;
        if (abi < 4) {
            String why = abi < 0 ? "this kernel has no Landlock" : abi == 0 ? "Landlock is turned off in this kernel"
                    : "this kernel's Landlock is ABI " + abi + ", and confining the network needs ABI 4 (Linux 6.7)";
            return unconfined(warn, why);
        }
        Rules rules = rules();
        try (Arena arena = Arena.ofConfined()) {
            int r = (int) shim.landlock.invokeExact(Shim.strings(arena, rules.read), rules.read.size(),
                    Shim.strings(arena, rules.readWrite), rules.readWrite.size(), warn ? 1 : 0);
            if (r == 0) return "Landlock ABI " + abi + ", every thread";
            String why = shim.lastError();
            if (r == 1) {
                LOG.log(System.Logger.Level.WARNING, "fornax-av's worker is confined by Landlock on its decoding threads only: " + why
                        + ". The JVM's other threads are not. Confinement.Unconfined.REFUSE refuses to decode here.");
                return "Landlock ABI " + abi + ", this thread only";
            }
            if (warn && why.contains("can't confine every thread")) return unconfined(true, why);
            throw new IllegalStateException("fornax-av's worker could not confine itself with Landlock: " + why);
        }
    }

    private static String unconfined(boolean warn, String why) {
        if (!warn) throw new IllegalStateException("fornax-av refuses to decode unconfined: " + why + ". Its worker confines itself with Landlock, "
                + "which needs Linux 6.7 or later with Landlock on, confining every thread of a process at once. Open the decoder with "
                + "Confinement.DEFAULT.withWhenUnconfined(Confinement.Unconfined.WARN) to decode without it.");
        LOG.log(System.Logger.Level.WARNING, "fornax-av's worker decodes WITHOUT Landlock: " + why + ". It is a separate process with a small "
                + "heap and memory limits, and nothing more confines it.");
        return "none (" + why + ")";
    }

    /** The paths the worker keeps, by what it may do there. */
    record Rules(List<String> read, List<String> readWrite) {}

    /**
     * What a running worker JVM needs once it has started, found by running fornax-av's tests (every format, streams,
     * crashes, time limits, big answers through shared memory) under Landlock and taking away all that they pass without:
     * its JDK, read (the classes, libraries and time-zone data it loads lazily, and what links in it lead to), the
     * ffmpeg folder, read,
     * its class path, read, and its shared-memory folder, read and written (its parent's big payloads and its own
     * answers). Nothing of /proc, /sys, /dev or /etc: what the JVM reads there it reads as it starts, before this, and
     * what it might read later (cgroup limits, the local time zone) it does without, falling back as it does in a
     * container. Every other right Landlock knows is denied: no other file is read, written, made or removed, and nothing
     * at all is run (loading a library maps it, which Landlock's execute right doesn't govern: only execve does).
     */
    static Rules rules() {
        Set<String> read = new LinkedHashSet<>(), readWrite = new LinkedHashSet<>();
        Path javaHome = Path.of(System.getProperty("java.home"));
        read.add(real(javaHome));
        read.addAll(linkedOut(javaHome));
        read.add(real(Shim.load().folder));
        for (String e : System.getProperty("java.class.path", "").split(File.pathSeparator)) if (!e.isBlank()) read.add(real(Path.of(e)));
        WorkerMain.sharedDirectory().ifPresent(d -> readWrite.add(real(d)));
        return new Rules(List.copyOf(read), List.copyOf(readWrite));
    }

    /**
     * What links in the JDK lead to outside it: a distribution's JDK links its time-zone data, certificates and some
     * libraries to where the system keeps them (Fedora's tzdb.dat is /usr/share/javazi-1.8/tzdb.dat).
     */
    private static List<String> linkedOut(Path javaHome) {
        Path home = Path.of(real(javaHome));
        try (var all = java.nio.file.Files.walk(javaHome, 4)) {
            return all.filter(java.nio.file.Files::isSymbolicLink).map(Sandbox::real).filter(t -> !Path.of(t).startsWith(home)).distinct().toList();
        } catch (IOException | java.io.UncheckedIOException e) {
            return List.of();
        }
    }

    private static String real(Path p) {
        try { return p.toRealPath().toString(); } catch (IOException e) { return p.toAbsolutePath().toString(); }
    }

}
