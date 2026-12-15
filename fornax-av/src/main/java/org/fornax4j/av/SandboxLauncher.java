package org.fornax4j.av;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.fornax4j.Worker;

/**
 * On Linux, the worker's JVM is started through {@code fornax-av-sandbox} (native/ffmpeg/fornax_av_sandbox.c, beside
 * the shim): a small single-threaded program that connects to the worker's socket and makes that connection the JVM's
 * standard input (its channel: {@link Worker.Launcher#passesChannel()}), confines itself with Landlock, no_new_privs and
 * a system-call filter, then runs the JVM in its own place, so every thread the JVM ever has is confined from its first
 * instruction. A JVM can't do that to itself: by the time it could, it has dozens of threads, and confining them all at
 * once needs a kernel few have.
 *
 * <p>This, in the application's process, works out the rules before each start ({@link #prefix}), and the worker
 * checks once it runs that it is confined ({@link Sandbox}). What the worker may do, all found by running fornax-av's
 * tests under it and taking away all they pass without:
 * <ul>
 *   <li><b>read</b>: its JDK ({@code java.home}'s real path, and what links in it lead to outside it: a distribution's
 *   JDK links its time-zone data and certificates to where the system keeps them); the ffmpeg folder; its class path;
 *   the system libraries those link to (each by name, found as the dynamic loader finds them: {@link Elf}) and the
 *   loader's cache, {@code /etc/ld.so.cache}; and glibc's locale data ({@code /usr/lib/locale}), without which the JVM
 *   takes its file names as ASCII; and its own {@code /proc/self/status} (the launcher's, the same process), from which
 *   it sets its memory limits. Nothing else of /proc, nor /sys, /dev or /etc: the JVM does without what it
 *   would read there (cgroup limits among them, so in a container it sees the host's CPUs; its heap is set anyway);</li>
 *   <li><b>read and write</b>: its shared-memory folder, alone: files read, written, made, truncated and removed;</li>
 *   <li><b>run</b>: {@code java} itself and its dynamic loader (the kernel opens both to run it), nothing else;</li>
 *   <li><b>read and write {@code /dev/null}</b>, which Java opens for its channel ({@link System#inheritedChannel()}).</li>
 * </ul>
 * And no TCP, nor UDP where the ABI has it (10); no abstract Unix sockets or signals outside it (6), no Unix sockets by
 * path (9). The system-call filter, on every ABI: no socket of any kind is made (socket, socketpair and io_uring fail
 * with EPERM), so the worker's one socket is the channel it was given; and no signal goes to another process (kill,
 * tgkill and the like reach only the worker itself; nor does the kernel's SIGIO, F_SETOWN and its ioctls being denied).
 */
final class SandboxLauncher implements Worker.Launcher {
    static final String PROGRAM = "fornax-av-sandbox";
    private static final Map<Path, Abi> ABIS = new ConcurrentHashMap<>();

    /**
     * The Landlock ABI the launcher found (1 up, 0 off, -1 none), or why it couldn't be asked; {@code settled} when that
     * is the kernel's answer, not a probe that was interrupted or didn't finish in time, which a later ask may get.
     */
    record Abi(int abi, String why, boolean settled) {
        Abi(int abi, String why) { this(abi, why, true); }
    }

    final Path program;
    final int abi;
    private final List<String> rules;   // --read and --exec, the same for every start
    private volatile Path lastShared;   // for tests
    /** For tests: options put before the rules, which only the launcher's test copy knows (--test-landlock-abi, --test-filter). */
    volatile List<String> testOptions = List.of();

    private SandboxLauncher(Path program, int abi, List<String> rules) {
        this.program = program;
        this.abi = abi;
        this.rules = rules;
    }

    /** The launcher in {@code folder}, the ffmpeg folder the worker loads from, confining it at {@code abi}. */
    static SandboxLauncher of(Path folder, Path program, int abi, String classPath) {
        return new SandboxLauncher(program, abi, rules(folder, classPath));
    }

    /** {@code fornax-av-sandbox} in the ffmpeg folder, made runnable (a jar's copy is extracted without that). */
    static Path program(Path folder) {
        Path p = folder.resolve(PROGRAM);
        if (Files.isRegularFile(p) && !Files.isExecutable(p)) {
            try { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------")); } catch (IOException | UnsupportedOperationException ignored) {}
        }
        return p;
    }

    /**
     * The Landlock ABI this kernel offers, as {@code program --abi} says, asked once per program: a settled answer is
     * kept, and one that isn't (an interrupted ask, or one that didn't answer in time) is asked again next time.
     */
    static Abi abi(Path program) {
        Abi known = ABIS.get(program);
        if (known != null) return known;
        Abi found = ask(program);
        return found.settled() ? Objects.requireNonNullElse(ABIS.putIfAbsent(program, found), found) : found;
    }

    private static Abi ask(Path p) {
        if (!Files.isRegularFile(p)) return new Abi(-1, "there is no " + PROGRAM + " in " + p.getParent() + " to start its worker confined");
        Process proc = null;
        try {
            ProcessBuilder b = new ProcessBuilder(p.toString(), "--abi").redirectErrorStream(true);
            b.environment().clear();
            proc = b.start();
            proc.getOutputStream().close();
            String out = new String(proc.getInputStream().readNBytes(4096), StandardCharsets.UTF_8).trim();
            if (!proc.waitFor(10, TimeUnit.SECONDS)) { proc.destroyForcibly(); return new Abi(-1, p + " --abi didn't answer", false); }
            if (proc.exitValue() != 0 || !out.matches("-?[0-9]+")) return new Abi(-1, p + " --abi failed (exit " + proc.exitValue() + "): " + out);
            return new Abi(Integer.parseInt(out), null);
        } catch (IOException e) {
            if (proc != null) proc.destroyForcibly();
            return new Abi(-1, "could not run " + p + ": " + e.getMessage());
        } catch (InterruptedException e) {
            proc.destroyForcibly();   // started: the interrupt can only come from waitFor
            Thread.currentThread().interrupt();
            return new Abi(-1, "interrupted while asking " + p + " for the Landlock ABI", false);
        }
    }

    /** The folder the last start was given: for tests. */
    Path lastShared() { return lastShared; }

    @Override public List<String> prefix(Path socket, Path shared) {
        checkPrivate(shared);
        lastShared = shared;
        List<String> cmd = new ArrayList<>();
        cmd.add(program.toString());
        cmd.addAll(testOptions);
        cmd.add("--connect");
        cmd.add(socket.toString());
        cmd.addAll(rules);
        cmd.add("--write");
        cmd.add(shared.toString());
        cmd.add("--");
        return cmd;
    }

    /** The launcher connects to the worker's socket before it confines itself, and passes the connection to the JVM. */
    @Override public boolean passesChannel() { return true; }

    /**
     * The shared-memory folder must be the worker's alone: a folder (not a link), this user's, mode 0700. Worker makes
     * it so; this checks before it is handed over, as the launcher checks again before it confines itself.
     */
    static void checkPrivate(Path dir) {
        try {
            PosixFileAttributes a = Files.readAttributes(dir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            Object owner = Files.getAttribute(dir, "unix:uid", LinkOption.NOFOLLOW_LINKS), me = Files.getAttribute(Path.of("/proc/self"), "unix:uid");
            String perms = PosixFilePermissions.toString(a.permissions());
            String why = !a.isDirectory() ? "isn't a folder" + (a.isSymbolicLink() ? " but a link" : "")
                    : !owner.equals(me) ? "belongs to user " + owner + ", not this one (" + me + ")"
                    : !perms.equals("rwx------") ? "has permissions " + perms + ", not rwx------" : null;
            if (why != null) throw new IllegalStateException("fornax-av won't start its worker with the shared-memory folder " + dir + ": it " + why);
        } catch (IOException e) {
            throw new UncheckedIOException("fornax-av could not check its worker's shared-memory folder " + dir, e);
        }
    }

    /** --read and --exec for each start: see the class's comment. */
    static List<String> rules(Path ffmpeg, String classPath) {
        Set<String> read = new LinkedHashSet<>();
        Path javaHome = Path.of(System.getProperty("java.home"));
        read.add(real(javaHome));
        read.addAll(linkedOut(javaHome));
        read.add(real(ffmpeg));
        for (String e : classPath.split(File.pathSeparator)) if (!e.isBlank()) read.add(real(Path.of(e)));
        Path java = javaHome.resolve("bin").resolve("java");   // as Worker names it: the launcher runs only what it is told it may
        Libraries libs = libraries(java, javaHome, ffmpeg);
        read.addAll(libs.files);
        for (String f : List.of("/etc/ld.so.cache", "/usr/lib/locale")) if (Files.exists(Path.of(f))) read.add(f);
        read.add("/proc/self/status");   // opened by the launcher: its own, which is the JVM's (the same pid); for the memory limits
        List<String> out = new ArrayList<>();
        for (String r : read) { out.add("--read"); out.add(r); }
        out.add("--exec");
        out.add(java.toString());
        libs.interpreter.ifPresent(i -> { out.add("--exec"); out.add(i); });
        return List.copyOf(out);
    }

    private record Libraries(Optional<String> interpreter, List<String> files) {}

    /**
     * The system libraries the JVM and ffmpeg's libraries link to, and theirs in turn: from java, the libraries in the
     * JDK this JVM has loaded (what the worker's same JVM loads too), and the ffmpeg folder's.
     */
    private static Libraries libraries(Path java, Path javaHome, Path ffmpeg) {
        Path home = Path.of(real(javaHome));
        List<Path> roots = new ArrayList<>(List.of(java));
        Set<Path> systemDirs = new LinkedHashSet<>();
        for (Path mapped : mapped()) {
            if (mapped.startsWith(home)) roots.add(mapped);
            else if (mapped.getParent() != null) systemDirs.add(mapped.getParent());
        }
        if (roots.size() == 1) roots.addAll(list(home.resolve("lib"), home.resolve("lib").resolve("server")));
        roots.addAll(list(ffmpeg));
        String arch = System.getProperty("os.arch").equals("amd64") ? "x86_64" : System.getProperty("os.arch");
        for (String d : List.of("/lib64", "/usr/lib64", "/lib", "/usr/lib", "/lib/" + arch + "-linux-gnu", "/usr/lib/" + arch + "-linux-gnu"))
            systemDirs.add(Path.of(d));
        String interpreter = null;
        Set<String> files = new LinkedHashSet<>();
        Set<Path> seen = new HashSet<>();
        Deque<Path> todo = new ArrayDeque<>(roots);
        while (!todo.isEmpty()) {
            Path f = todo.pop();
            if (!seen.add(f)) continue;
            Elf elf = Elf.read(f);
            if (interpreter == null && elf.interpreter().isPresent()) interpreter = elf.interpreter().get();
            List<Path> dirs = new ArrayList<>();
            for (String r : elf.runpath()) dirs.add(Path.of(r.replace("$ORIGIN", String.valueOf(f.getParent())).replace("${ORIGIN}", String.valueOf(f.getParent()))));
            dirs.addAll(systemDirs);
            for (String name : elf.needed()) {
                for (Path d : dirs) {
                    Path lib = d.resolve(name);
                    if (Files.isRegularFile(lib)) {
                        Path r = Path.of(real(lib));
                        if (!r.startsWith(home) && !r.startsWith(Path.of(real(ffmpeg)))) files.add(r.toString());
                        todo.add(r);
                        break;
                    }
                }
            }
        }
        if (interpreter != null) files.add(real(Path.of(interpreter)));
        return new Libraries(Optional.ofNullable(interpreter), List.copyOf(files));
    }

    /** The files this process has mapped (/proc/self/maps), or none if it can't be read. */
    private static List<Path> mapped() {
        try {
            Set<Path> out = new LinkedHashSet<>();
            for (String line : Files.readAllLines(Path.of("/proc/self/maps"))) {
                int slash = line.indexOf('/');
                if (slash > 0 && !line.endsWith(" (deleted)")) out.add(Path.of(line.substring(slash)));
            }
            return out.stream().filter(p -> p.getFileName().toString().contains(".so") || p.getFileName().toString().equals("java")).toList();
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    private static List<Path> list(Path... dirs) {
        List<Path> out = new ArrayList<>();
        for (Path d : dirs) {
            try (var s = Files.list(d)) { s.filter(p -> p.getFileName().toString().contains(".so")).forEach(out::add); }
            catch (IOException | UncheckedIOException ignored) {}
        }
        return out;
    }

    /**
     * What links in the JDK lead to outside it: a distribution's JDK links its time-zone data, certificates and some
     * libraries to where the system keeps them (Fedora's tzdb.dat is /usr/share/javazi-1.8/tzdb.dat).
     */
    private static List<String> linkedOut(Path javaHome) {
        Path home = Path.of(real(javaHome));
        try (var all = Files.walk(javaHome, 4)) {
            return all.filter(Files::isSymbolicLink).map(SandboxLauncher::real).filter(t -> !Path.of(t).startsWith(home)).distinct().toList();
        } catch (IOException | UncheckedIOException e) {
            return List.of();
        }
    }

    static String real(Path p) {
        try { return p.toRealPath().toString(); } catch (IOException e) { return p.toAbsolutePath().toString(); }
    }

    @Override public String toString() { return PROGRAM + " (Landlock ABI " + abi + " and a system-call filter)"; }
}
