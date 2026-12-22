package org.fornax4j.cli;

import org.fornax4j.api.ServerDiscovery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code SharedServer.connect()} (#939) against the real launcher: the installed distribution's bin/fornax
 * ({@code installDist}, which the test task runs first), named as an app names its bundled one, in an app whose home
 * has nothing installed so that it is the one used, starting a real {@code fornax server --detach} on the CPU,
 * offline with an empty cache (no model, so no engine loads) and a data directory under tmp. Each app is a JVM of its
 * own ({@link ConnectMain}) that quits once connected. Every launcher is reached through a wrapper that adds
 * {@code --port=0}, so a server on the default port (a real one, on a developer's machine) is never in the way, and
 * counts its runs. The route is a session of its own
 * ({@code -Dfornax.detach.route=session} in {@code JAVA_OPTS}), so no test touches the user's systemd. Every server a
 * test starts is stopped after it.
 */
@EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "--detach is for Linux and macOS")
class SharedServerLaunchTest {
    @TempDir Path tmp;

    /** The pids of the servers started, stopped after each test, pass or fail. */
    private final List<Long> started = new ArrayList<>();

    @AfterEach
    void stopServers() {
        ServerDiscovery.read(ServerDiscovery.file(data())).ifPresent(s -> started.add(s.pid()));
        for (long pid : started)
            ProcessHandle.of(pid).ifPresent(p -> {
                p.destroy();   // SIGTERM: it stops as it does at Ctrl-C
                try { p.onExit().get(20, TimeUnit.SECONDS); }
                catch (Exception e) { p.destroyForcibly(); }
            });
    }

    Path data() { return tmp.resolve("data"); }

    static Path install() { return LauncherTest.install().toAbsolutePath(); }

    /** This JVM's java, which the launcher runs as FORNAX_JAVA: the one the tests build for. */
    static String java() { return ProcessHandle.current().info().command().orElseThrow(); }

    /** A wrapper at {@code at} that counts its runs in {@code at.runs} and runs {@code launcher} with --port=0. */
    Path wrapper(Path at, Path launcher) throws IOException {
        Files.createDirectories(at.getParent());
        Files.writeString(at, "#!/bin/sh\necho run >> '" + at + ".runs'\nexec '" + launcher + "' \"$@\" --port=0\n");
        Files.setPosixFilePermissions(at, PosixFilePermissions.fromString("rwx------"));
        return at;
    }

    Path launcher() throws IOException { return wrapper(tmp.resolve("launcher/fornax"), install().resolve("bin/fornax")); }

    static int runs(Path wrapper) throws IOException {
        Path f = Path.of(wrapper + ".runs");
        return Files.exists(f) ? Files.readAllLines(f).size() : 0;
    }

    /**
     * An app's JVM, connecting with {@code launcher} as its bundled one. An installed launcher comes before an app's
     * own, so the app is given a home of its own under tmp, where nothing is installed ({@code user.home}, which the
     * JVM reads from the user database rather than {@code HOME}, and {@code HOME} for the launcher), and none of the
     * variables that move install.sh's paths or name a launcher in place of the app's.
     */
    ProcessBuilder app(Path launcher) throws IOException {
        Path home = Files.createDirectories(tmp.resolve("home"));
        var pb = ChildJvm.builder(tmp, "-Duser.home=" + home, ConnectMain.class.getName(), launcher.toString(), "120");
        pb.environment().put("HOME", home.toString());
        pb.environment().keySet().removeAll(List.of("XDG_DATA_HOME", "FORNAX_HOME", "FORNAX_BIN_DIR",
                "FORNAX_SERVER_COMMAND"));
        pb.environment().put("FORNAX_JAVA", java());
        pb.environment().remove("FORNAX_CLI_LIB");
        pb.environment().put("JAVA_OPTS", DetachTest.SESSION);
        pb.environment().remove("FORNAX_OPTS");
        return pb;
    }

    record Run(int code, String out, String err) {
        @Override public String toString() { return "exit " + code + "\nstdout:\n" + out + "stderr:\n" + err; }

        long pid() {
            Matcher m = Pattern.compile("(?m)^pid (\\d+)$").matcher(out);
            assertTrue(m.find(), this::toString);
            return Long.parseLong(m.group(1));
        }
    }

    /** Starts {@code pb}, its stdout read and its stderr to a file. */
    record Started(Process p, StringBuffer out, Thread reader, Path err) {}

    Started begin(ProcessBuilder pb) throws IOException {
        Path errFile = Files.createTempFile(tmp, "stderr", ".txt");
        pb.redirectErrorStream(false).redirectError(errFile.toFile());
        Process p = pb.start();
        var out = new StringBuffer();
        return new Started(p, out, ChildJvm.read(p, out, null, new CompletableFuture<>()), errFile);
    }

    Run finish(Started s) throws Exception {
        try {
            assertTrue(s.p().waitFor(3, TimeUnit.MINUTES), s.out()::toString);
            assertTrue(s.reader().join(java.time.Duration.ofSeconds(10)), s.out()::toString);
            ServerDiscovery.read(ServerDiscovery.file(data())).ifPresent(f -> started.add(f.pid()));
            var run = new Run(s.p().exitValue(), s.out().toString(), Files.readString(s.err()));
            Matcher named = Pattern.compile("\\(pid (\\d+)\\)").matcher(run.err());
            while (named.find()) started.add(Long.parseLong(named.group(1)));
            return run;
        } finally {
            s.p().descendants().forEach(d -> started.add(d.pid()));
            s.p().destroyForcibly();
        }
    }

    Run connect(Path launcher) throws Exception { return finish(begin(app(launcher))); }

    /** The server an app started outlives the app, and the data directory attests it; a second app joins it. */
    @Test
    void theServerAnAppStartsOutlivesItAndTheNextAppJoinsIt() throws Exception {
        Path launcher = launcher();
        Run first = connect(launcher);
        assertEquals(0, first.code(), first::toString);
        long pid = first.pid();
        started.add(pid);
        assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "it outlives the app: " + first);
        assertEquals(pid, ServerDiscovery.find(data()).orElseThrow().pid(), "attested");
        assertEquals(1, runs(launcher));
        String version = System.getProperty("fornax.cli.version");
        assertTrue(first.out().contains("version " + version), first::toString);
        // the client's version, from fornax-api's manifest, as the default range's lower bound: the check ran
        assertTrue(first.out().contains("versions=[" + version + ","), first::toString);

        Run second = connect(launcher);
        assertEquals(0, second.code(), second::toString);
        assertEquals(pid, second.pid(), "the same server");
        assertEquals(1, runs(launcher), "nothing started for the second app");
    }

    /** Two apps that start one at once end up on one server: the second server exits as already running. */
    @Test
    void twoAppsAtOnceEndWithOneServer() throws Exception {
        Path launcher = launcher();
        Started a = begin(app(launcher)), b = begin(app(launcher));
        Run ra = finish(a), rb = finish(b);
        assertEquals(0, ra.code(), ra::toString);
        assertEquals(0, rb.code(), rb::toString);
        assertEquals(ra.pid(), rb.pid(), "one server for both:\n" + ra + "\n" + rb);
        assertTrue(runs(launcher) >= 1 && runs(launcher) <= 2, "each app ran it at most once");
        started.add(ra.pid());
        assertEquals(ra.pid(), ServerDiscovery.find(data()).orElseThrow().pid());
        if (OS.LINUX.isCurrentOs()) assertEquals(List.of(ra.pid()), servers(), "no second server left running");
    }

    /**
     * An app's own launcher, rendered as an app that bundles Fornax4j renders bin/fornax (its java and jars filled
     * in), with nothing installed: the server is started through it, and runs as it says.
     */
    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "the server's command line is read from /proc")
    void anAppsBundledLauncherStartsTheServer() throws Exception {
        Path bundled = tmp.resolve("app/bin/fornax");
        Files.createDirectories(bundled.getParent());
        String script = Files.readString(install().resolve("bin/fornax"), StandardCharsets.UTF_8);
        for (var e : Map.of("@FORNAX_JAVA@", java(), "@FORNAX_CLI_LIB@", install().resolve("lib").toString()).entrySet())
            script = script.replace("'" + e.getKey() + "'", "'" + e.getValue() + "'");
        Files.writeString(bundled, script);
        Files.setPosixFilePermissions(bundled, PosixFilePermissions.fromString("rwx------"));
        Path launcher = wrapper(tmp.resolve("app/bin/fornax-for-test"), bundled);

        var pb = app(launcher);
        pb.environment().remove("FORNAX_JAVA");   // the bundled launcher's own java, as rendered
        pb.environment().put("JAVA_HOME", "/nonexistent");
        Run run = finish(begin(pb));
        assertEquals(0, run.code(), run::toString);
        long pid = run.pid();
        started.add(pid);
        String cmdline = Files.readString(Path.of("/proc", Long.toString(pid), "cmdline")).replace('\0', ' ');
        assertTrue(cmdline.contains("-Dfornax.launcher=" + bundled.toRealPath()), cmdline);
        assertTrue(cmdline.startsWith(java() + " "), cmdline);
        assertEquals(pid, ServerDiscovery.find(data()).orElseThrow().pid());
    }

    /** The pids of the fornax servers running for this test's data directory: their environment names it. */
    List<Long> servers() {
        String dataDir = ServerDiscovery.DATA_DIR_ENV + "=" + data().toAbsolutePath();
        return ProcessHandle.allProcesses().filter(p -> {
            try {
                String cmd = Files.readString(Path.of("/proc", Long.toString(p.pid()), "cmdline"));
                if (!cmd.contains("org.fornax4j.cli.Main\0server")) return false;
                return List.of(Files.readString(Path.of("/proc", Long.toString(p.pid()), "environ")).split("\0"))
                        .contains(dataDir);
            } catch (IOException | RuntimeException e) {
                return false;   // gone, or another user's
            }
        }).map(ProcessHandle::pid).toList();
    }
}
