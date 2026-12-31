package org.fornax4j.cli;

import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.cli.Args.UsageException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax server --detach}, each run in a JVM of its own as an app would start it, offline with an empty cache
 * (no model, so no engine loads): the server it starts outlives it. Every server a test starts is stopped after it.
 * Each takes the route of a session of its own ({@link DetachRoute#ROUTE_PROPERTY}), which every machine has; the
 * route's choice is {@link DetachRouteTest}'s, and the systemd-run route {@link DetachSystemdTest}'s.
 */
@EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "--detach is for Linux and macOS")
class DetachTest {
    @TempDir Path tmp;

    /** The pids of the servers started, stopped after each test, pass or fail. */
    private final List<Long> started = new ArrayList<>();

    @AfterEach
    void stopServers() throws Exception {
        // a server the test didn't get to record: its discovery file names it
        ServerDiscovery.read(ServerDiscovery.file(data())).ifPresent(s -> started.add(s.pid()));
        for (long pid : started)
            ProcessHandle.of(pid).ifPresent(p -> {
                p.destroy();   // SIGTERM: it stops as it does at Ctrl-C, deleting what it keeps in tmp
                try { p.onExit().get(20, TimeUnit.SECONDS); }
                catch (Exception e) { p.destroyForcibly(); }
            });
    }

    Path data() { return tmp.resolve("data"); }

    /** The JVM option that makes the route a session of its own, whatever this machine has. */
    static final String SESSION = "-D" + DetachRoute.ROUTE_PROPERTY + "=session";

    /** A finished {@code fornax args}: its exit code, stdout, stderr, and how long it took. */
    record Run(int code, String out, String err, java.time.Duration took) {
        /** Both, for a failed assertion's message. */
        @Override public String toString() { return "exit " + code + "\nstdout:\n" + out + "stderr:\n" + err; }
    }

    /** Runs {@code fornax args} in its own JVM to its end, as an app would, recording the server it names. */
    Run fornax(String... args) throws Exception {
        var pb = ChildJvm.builder(tmp, SESSION, Main.class.getName());
        pb.command().addAll(List.of(args));
        return finish(pb);
    }

    /** Runs {@code pb} with stdout and stderr apart, to its end. */
    Run finish(ProcessBuilder pb) throws Exception {
        Path errFile = Files.createTempFile(tmp, "stderr", ".txt");
        pb.redirectErrorStream(false).redirectError(errFile.toFile());
        long t0 = System.nanoTime();
        Process p = pb.start();
        try {
            var out = new StringBuffer();
            Thread reader = ChildJvm.read(p, out, null, new java.util.concurrent.CompletableFuture<>());
            assertTrue(p.waitFor(3, TimeUnit.MINUTES), out::toString);
            assertTrue(reader.join(java.time.Duration.ofSeconds(10)), out::toString);
            var took = java.time.Duration.ofNanos(System.nanoTime() - t0);
            ServerDiscovery.read(ServerDiscovery.file(data())).ifPresent(s -> started.add(s.pid()));
            String err = Files.readString(errFile);
            // a child named in a refusal (one still starting, say) is stopped after the test too
            var named = java.util.regex.Pattern.compile("\\(pid (\\d+)\\)").matcher(err);
            while (named.find()) started.add(Long.parseLong(named.group(1)));
            return new Run(p.exitValue(), out.toString(), err, took);
        } finally {
            // a command that didn't end (a test that timed out) still has its server as a child, before it is killed
            p.descendants().forEach(d -> started.add(d.pid()));
            p.destroyForcibly();
        }
    }

    @Test
    void theServerOutlivesTheCommandThatStartedIt() throws Exception {
        Run run = fornax("server", "--port", "0", "--detach");
        assertEquals(0, run.code(), run::toString);
        var s = ServerDiscovery.find(data()).orElseThrow(() -> new AssertionError(run));   // it attests
        Path log = ServerDiscovery.hostDir(data().toAbsolutePath()).resolve(Detach.LOG_NAME);
        // stdout: the URL, as a server in the foreground prints it, then the pid; the words on stderr
        assertEquals(List.of(s.openAiBase().toString(), "pid " + s.pid()), run.out().lines().toList());
        assertTrue(run.err().contains("[fornax] serving at " + s.openAiBase() + " (pid " + s.pid() + "), detached; "
                + "its log is " + log), run::toString);
        assertTrue(ProcessHandle.of(s.pid()).map(ProcessHandle::isAlive).orElse(false), run::toString);
        // the command has ended (fornax waited for it) and the server still answers
        Thread.sleep(500);
        assertEquals(s.pid(), ServerDiscovery.find(data()).orElseThrow().pid());
    }

    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "read from /proc")
    void itRunsInASessionOfItsOwnWithStdinFromDevNull() throws Exception {
        Run run = fornax("server", "--port", "0", "--detach");
        assertEquals(0, run.code(), run::toString);
        long pid = ServerDiscovery.find(data()).orElseThrow().pid();
        long sid = session(pid);
        assertNotEquals(session(ProcessHandle.current().pid()), sid);
        assertEquals(pid, sid);   // it leads the session it made
        assertEquals(Path.of("/dev/null"), Files.readSymbolicLink(Path.of("/proc", Long.toString(pid), "fd", "0")));
        // SIGHUP ignored, inherited from nohup: bit 0 of SigIgn, a hex mask in /proc/<pid>/status
        String ignored = Files.readAllLines(Path.of("/proc", Long.toString(pid), "status")).stream()
                .filter(l -> l.startsWith("SigIgn:")).findFirst().orElseThrow().substring(7).strip();
        assertEquals(1, Long.parseLong(ignored, 16) & 1, ignored);
    }

    /** A process's session id: field 6 of {@code /proc/<pid>/stat}, the fourth after the command's closing bracket. */
    static long session(long pid) throws Exception {
        String stat = Files.readString(Path.of("/proc", Long.toString(pid), "stat"));
        return Long.parseLong(stat.substring(stat.lastIndexOf(')') + 2).split(" ")[3]);
    }

    @Test
    void aSecondDetachForTheSameDataDirectoryExits3NamingTheFirst() throws Exception {
        Run first = fornax("server", "--port", "0", "--detach");
        assertEquals(0, first.code(), first::toString);
        var s = ServerDiscovery.find(data()).orElseThrow();
        Run second = fornax("server", "--port", "0", "--detach");
        assertEquals(Server.ALREADY_RUNNING, second.code(), second::toString);
        String named = "a Fornax4j server is already running at " + s.url() + " (pid " + s.pid() + ")";
        assertTrue(second.err().contains(named), second::toString);
        assertEquals("", second.out());
        assertEquals(s.pid(), ServerDiscovery.find(data()).orElseThrow().pid());   // the first is untouched
    }

    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "systemd-run is Linux's")
    void aSystemdRunThatJoinedAnotherStartsUnitExits3NamingItsServer() throws Exception {
        // another --detach for the data directory, with options of its own, took the unit's name first: its server
        // isn't this command's, so it is said to be running already, as a session's second start says it
        Run first = fornax("server", "--port", "0", "--detach");
        assertEquals(0, first.code(), first::toString);
        var s = ServerDiscovery.find(data()).orElseThrow();
        String unit = "fornax4j-0.4-0123abcd.service";
        var h = new DetachRouteTest.FakeHost();
        h.executables.add(Path.of("/usr/bin/systemctl"));
        h.answers = c -> new DetachRoute.Done(0, c.contains("show -p ActiveState --value") ? "active\n" : "");
        h.cgroups.put(Long.toString(s.pid()), "0::/user.slice/user@1000.service/app.slice/" + unit + "\n");
        var joined = new DetachRoute.SystemdRunStart(new DetachRouteTest.Exited(1), unit, tmp.resolve("log"), 0, h);
        var out = new ByteArrayOutputStream();
        var e = assertThrows(Main.Failure.class, () -> Detach.await(joined, data(), java.time.Duration.ofSeconds(10),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(new ByteArrayOutputStream())));
        assertEquals(Server.ALREADY_RUNNING, e.code, e.getMessage());
        assertEquals("a Fornax4j server is already running at " + s.url() + " (pid " + s.pid() + ")",
                e.getMessage());
        assertEquals("", out.toString(StandardCharsets.UTF_8), "no URL: it isn't this command's server");
    }

    /**
     * fornax server stop (#1383): the detached server asked with its discovery token (POST /v1/shutdown), and waited
     * for: it has ended, its file gone, its log saying why.
     */
    @Test
    void serverStopStopsTheDetachedServer() throws Exception {
        Run run = fornax("server", "--port", "0", "--detach");
        assertEquals(0, run.code(), run::toString);
        var s = ServerDiscovery.find(data()).orElseThrow(() -> new AssertionError(run));
        var server = ProcessHandle.of(s.pid()).orElseThrow();
        Run stop = fornax("server", "stop");
        assertEquals(0, stop.code(), stop::toString);
        assertEquals(List.of("stopped the Fornax4j server at " + s.url() + " (pid " + s.pid() + ")"),
                stop.out().lines().toList(), stop::toString);
        assertFalse(Files.exists(ServerDiscovery.file(data())), "its server.json has gone");
        server.onExit().get(30, TimeUnit.SECONDS);   // its models unloaded, then it exits
        Path log = ServerDiscovery.hostDir(data().toAbsolutePath()).resolve(Detach.LOG_NAME);
        assertTrue(Files.readString(log).contains("stopping, as asked with the discovery token (POST /v1/shutdown)"),
                Files.readString(log));
        // none now: exit 0 all the same, for a script
        Run again = fornax("server", "stop");
        assertEquals(0, again.code(), again::toString);
        assertEquals("no Fornax4j server is running for " + data().toAbsolutePath() + "\n", again.out());
    }

    /**
     * A server in the foreground, this test's child, so its exit code shows: stopped through fornax-api's
     * SharedServer.stop() from this JVM, it exits 0 with its server.json gone.
     */
    @Test
    void sharedServerStopEndsAServerWithExit0() throws Exception {
        var pb = ChildJvm.builder(tmp, Main.class.getName());
        pb.command().addAll(List.of("server", "--port", "0", "--shutdown-seconds", "5"));
        Process server = pb.redirectErrorStream(true).redirectOutput(tmp.resolve("server.out").toFile()).start();
        started.add(server.pid());
        long until = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (ServerDiscovery.find(data()).isEmpty()) {
            assertTrue(server.isAlive(), () -> read(tmp.resolve("server.out")));
            assertTrue(System.nanoTime() < until, "serving within 2 minutes");
            Thread.sleep(100);
        }
        var r = org.fornax4j.api.SharedServer.stop(org.fornax4j.api.SharedServer.Options.builder()
                .dataDir(data().toAbsolutePath()).build());
        assertEquals(org.fornax4j.api.SharedServer.StopResult.Outcome.STOPPED, r.outcome(), r.reason());
        assertEquals(server.pid(), r.pid());
        assertTrue(server.waitFor(30, TimeUnit.SECONDS), () -> read(tmp.resolve("server.out")));
        assertEquals(0, server.exitValue(), () -> read(tmp.resolve("server.out")));
        assertFalse(Files.exists(ServerDiscovery.file(data())), "its server.json has gone");
    }

    private static String read(Path p) {
        try { return Files.readString(p); }
        catch (java.io.IOException e) { return e.toString(); }
    }

    /** A server.json naming a live process that isn't the server: not running, the process and the file left alone. */
    @Test
    void serverStopLeavesAPidThatIsntTheServerAlone() throws Exception {
        Process other = new ProcessBuilder("sleep", "120").start();
        try {
            Path file = ServerDiscovery.file(data().toAbsolutePath());
            Files.createDirectories(file.getParent(), PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            // a port nothing answers on with this token: the pid of a server that crashed, given to another process
            try (var free = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
                int port = free.getLocalPort();
                Files.writeString(file, "{\"format\": 1, \"url\": \"http://127.0.0.1:" + port + "\", \"port\": " + port
                        + ", \"pid\": " + other.pid() + ", \"version\": \"0.4.9\", \"token\": \"abc\", "
                        + "\"started\": \"2026-12-18T05:12:09Z\"}");
            }
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            Run stop = fornax("server", "stop", "--wait", "5");
            assertEquals(0, stop.code(), stop::toString);
            assertEquals("no Fornax4j server is running for " + data().toAbsolutePath() + "\n", stop.out());
            assertTrue(other.isAlive(), "never signalled");
            assertTrue(Files.exists(file));
        } finally {
            other.destroyForcibly().waitFor();
        }
    }

    @Test
    void theLogIsOwnerOnlyAndAppendedTo() throws Exception {
        Path hostDir = ServerDiscovery.hostDir(data().toAbsolutePath());
        Files.createDirectories(hostDir);
        Path log = hostDir.resolve(Detach.LOG_NAME);
        Files.writeString(log, "an earlier server's line\n");
        Files.setPosixFilePermissions(log, PosixFilePermissions.fromString("rw-r--r--"));
        Run run = fornax("server", "--port", "0", "--detach");
        assertEquals(0, run.code(), run::toString);
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(log));
        String text = Files.readString(log);
        assertTrue(text.startsWith("an earlier server's line\n"), text);
        assertTrue(text.contains("serving an OpenAI-compatible API"), text);   // the server's own output
    }

    @Test
    void aLogOverTheCapIsSetAsideAsServerLog1() throws Exception {
        Path hostDir = Files.createDirectories(tmp.resolve("hosts").resolve("box"));
        Path log = hostDir.resolve(Detach.LOG_NAME), old = hostDir.resolve(Detach.LOG_NAME + ".1");
        Files.writeString(old, "the log before last\n");
        try (var f = new java.io.RandomAccessFile(log.toFile(), "rw")) { f.setLength(Detach.LOG_CAP + 1); }
        Files.setPosixFilePermissions(log, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(log, Detach.log(hostDir));
        assertEquals(0, Files.size(log), "a new one begun");
        assertEquals(Detach.LOG_CAP + 1, Files.size(old), "the one over the cap, in place of the one before");
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(old));
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(log));
        // at the cap, it is kept and appended to
        Files.delete(log);
        try (var f = new java.io.RandomAccessFile(log.toFile(), "rw")) { f.setLength(Detach.LOG_CAP); }
        Detach.log(hostDir);
        assertEquals(Detach.LOG_CAP, Files.size(log));
        assertEquals(Detach.LOG_CAP + 1, Files.size(old));
    }

    @Test
    void theLogOfAServerStillStartingIsNeverSetAside() throws Exception {
        // one that holds the lock without a server.json yet (left going on after exit 4, say) writes to server.log:
        // renamed, its output would go on into server.log.1, and the next rename would delete it
        Path hostDir = Files.createDirectories(tmp.resolve("hosts").resolve("box"));
        Path log = hostDir.resolve(Detach.LOG_NAME);
        try (var f = new java.io.RandomAccessFile(log.toFile(), "rw")) { f.setLength(Detach.LOG_CAP + 1); }
        try (var ch = java.nio.channels.FileChannel.open(hostDir.resolve("server.lock"),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            ch.lock();
            assertEquals(log, Detach.log(hostDir));
            assertEquals(Detach.LOG_CAP + 1, Files.size(log), "kept, and appended to");
            assertFalse(Files.exists(hostDir.resolve(Detach.LOG_NAME + ".1")));
        }
        Detach.log(hostDir);   // the lock let go: no server is writing it
        assertEquals(0, Files.size(log));
    }

    @Test
    void aLogOverTheCapIsNeverRenamedOverALinksTarget() throws Exception {
        // a link at server.log.1 is replaced by the rename, as a name; what it points to is left alone
        Path hostDir = Files.createDirectories(tmp.resolve("hosts").resolve("box"));
        Path target = Files.writeString(tmp.resolve("elsewhere"), "mine");
        Path old = hostDir.resolve(Detach.LOG_NAME + ".1");
        Files.createSymbolicLink(old, target);
        try (var f = new java.io.RandomAccessFile(hostDir.resolve(Detach.LOG_NAME).toFile(), "rw")) {
            f.setLength(Detach.LOG_CAP + 1);
        }
        Detach.log(hostDir);
        assertFalse(Files.isSymbolicLink(old));
        assertEquals(Detach.LOG_CAP + 1, Files.size(old));
        assertEquals("mine", Files.readString(target));
    }

    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "read from /proc")
    void theKeyReachesTheServerThroughItsEnvironmentNotItsCommandLine() throws Exception {
        String key = "detach-test-key-1188";
        Run run = fornax("server", "--port", "0", "--detach", "--api-key=" + key, "--data-dir", data().toString());
        assertEquals(0, run.code(), run::toString);
        long pid = ServerDiscovery.find(data()).orElseThrow().pid();
        String cmdline = Files.readString(Path.of("/proc", Long.toString(pid), "cmdline")).replace('\0', ' ');
        assertFalse(cmdline.contains(key), cmdline);
        assertFalse(cmdline.contains("--data-dir"), cmdline);
        assertFalse(cmdline.contains("--detach"), cmdline);
        List<String> env = List.of(Files.readString(Path.of("/proc", Long.toString(pid), "environ")).split("\0"));
        assertTrue(env.contains("FORNAX_API_KEY=" + key));
        assertTrue(env.contains(ServerDiscovery.DATA_DIR_ENV + "=" + data().toAbsolutePath()));
    }

    @Test
    void aLinkInPlaceOfTheLogIsRefused() throws Exception {
        Path hostDir = Files.createDirectories(tmp.resolve("hosts").resolve("box"));
        Path target = Files.writeString(tmp.resolve("elsewhere"), "");
        Files.createSymbolicLink(hostDir.resolve(Detach.LOG_NAME), target);
        var e = assertThrows(Main.Failure.class, () -> Detach.log(hostDir));
        assertTrue(e.getMessage().contains("isn't a file"), e.getMessage());
    }

    @Test
    void aHostFolderOthersMayWriteIsRefusedBeforeTheLogIsMade() throws Exception {
        // others could swap the log for a link between its check and the server's opening it, as the server refuses
        Path hostDir = Files.createDirectories(tmp.resolve("hosts").resolve("box"));
        Files.setPosixFilePermissions(hostDir, PosixFilePermissions.fromString("rwxrwxrwx"));
        var e = assertThrows(Main.Failure.class, () -> Detach.log(hostDir));
        assertTrue(e.getMessage().contains("chmod 700"), e.getMessage());
        assertFalse(Files.exists(hostDir.resolve(Detach.LOG_NAME)));
    }

    @Test
    void aFreshLogIsOwnerOnly() throws Exception {
        Path log = Detach.log(tmp.resolve("hosts").resolve("box"));
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(log));
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(log.getParent()));
    }

    @Test
    void aServerThatFailsToStartGivesItsCodeAndTheEndOfItsLog() throws Exception {
        Path keys = tmp.resolve("no-such-keys-file");
        Run run = fornax("server", "--port", "0", "--detach", "--keys", keys.toString());
        assertEquals(1, run.code(), run::toString);
        assertTrue(run.err().contains("exited with code 1 before serving; the end of its log"), run::toString);
        assertTrue(run.err().contains(keys.toString()), run::toString);   // the server's own reason, from the log
        assertEquals("", run.out());
        assertTrue(ServerDiscovery.find(data()).isEmpty(), run::toString);
    }

    ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();

    /** {@code fornax args} in this JVM: for the refusals, which stop it before anything is started. */
    int run(String... argv) {
        out.reset();
        err.reset();
        return Main.run(argv, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @Test
    void contradictoryFlagsAreRefused() {
        assertEquals(2, run("server", "--detach", "--exit-on-stdin-eof", "--data-dir", data().toString()));
        assertTrue(err.toString().contains("--detach and --exit-on-stdin-eof contradict"), err.toString());
        assertEquals(2, run("server", "--detach", "--no-discovery", "--data-dir", data().toString()));
        assertTrue(err.toString().contains("--detach needs the discovery file, so leave out --no-discovery"),
                err.toString());
        assertFalse(Files.exists(data()));   // nothing started, nothing made
    }

    @Test
    void aHostTheServerWritesNoDiscoveryFileForFailsTheChildAtOnce() throws Exception {
        // the server's own rule, required in the child: it fails at build, rather than serve where nothing looks, and
        // this command says so as soon as it exits, not when the wait ends
        Run run = fornax("server", "--port", "0", "--detach", "--host", "127.0.0.2", "--api-key", "sk-detach-1188");
        assertEquals(1, run.code(), run::toString);
        assertTrue(run.err().contains("exited with code 1 before serving; the end of its log"), run::toString);
        assertTrue(run.err().contains("can't listen on 127.0.0.2, where it writes none"), run::toString);
        assertTrue(run.took().compareTo(java.time.Duration.ofSeconds(60)) < 0, run.took() + "\n" + run);
        assertTrue(ServerDiscovery.find(data()).isEmpty(), run::toString);
    }

    @Test
    void theWaitIsAWholeNumberOfSecondsForDetach() {
        for (String bad : List.of("0", "-5", "two", "1.5", "")) {
            assertEquals(2, run("server", "--detach", "--wait", bad, "--data-dir", data().toString()), bad);
            assertTrue(err.toString().contains("--wait must be"), err.toString());
        }
        assertEquals(2, run("server", "--wait", "5", "--data-dir", data().toString()));
        assertTrue(err.toString().contains("give it with --detach"), err.toString());
        assertFalse(Files.exists(data()));
        Args a = Args.parse(List.of("--detach", "--wait=7"), Server.OPTIONS, Server.FLAGS);
        assertEquals(java.time.Duration.ofSeconds(7), Detach.waitOption(a));
        assertEquals(Detach.WAIT, Detach.waitOption(Args.parse(List.of("--detach"), Server.OPTIONS, Server.FLAGS)));
        assertEquals(List.of("server"), Detach.serverArgs(a));   // the wait is this command's, not the server's
    }

    /** {@code fornax args} with the child started through {@code launcher}, a stand-in ({@link Detach#LAUNCHER_PROPERTY}). */
    Run fornaxThrough(Path launcher, String... args) throws Exception {
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"));
        var pb = ChildJvm.builder(tmp, SESSION, "-D" + Detach.LAUNCHER_PROPERTY + "=" + launcher.toAbsolutePath(),
                Main.class.getName());
        pb.command().addAll(List.of(args));
        return finish(pb);
    }

    @Test
    void aChildStillStartingWhenTheWaitEndsExits4AndGoesOn() throws Exception {
        // a child that doesn't serve within a 1 s wait
        Path slow = Files.writeString(tmp.resolve("slow-fornax"), "#!/bin/sh\nexec sleep 60\n");
        Run run = fornaxThrough(slow, "server", "--port", "0", "--detach", "--wait", "1");
        assertEquals(Detach.STILL_STARTING, run.code(), run::toString);
        assertTrue(run.err().contains("is still starting after 1 s, and goes on"), run::toString);
        assertEquals("", run.out());
    }

    @Test
    void aChildThatExits3SaysSoWithItsCode() throws Exception {
        // a child that lost the race for the lock to another start's server, and exits 3 as the server does
        Path lost = Files.writeString(tmp.resolve("lost-fornax"),
                "#!/bin/sh\necho 'fornax server: a Fornax4j server is starting'\nexit 3\n");
        Run run = fornaxThrough(lost, "server", "--port", "0", "--detach");
        assertEquals(Server.ALREADY_RUNNING, run.code(), run::toString);
        assertTrue(run.err().contains("exited with code 3 before serving; the end of its log"), run::toString);
    }

    @Test
    void aServerStartingWithTheLockHeldIsWaitedForAndNoChildStarted() throws Exception {
        // a server holding the lock, still starting so no server.json yet: a child would only wait for it, then exit 3
        Path hostDir = Detach.log(ServerDiscovery.hostDir(data().toAbsolutePath())).getParent();
        Path lock = hostDir.toRealPath().resolve("server.lock");
        try (var ch = java.nio.channels.FileChannel.open(lock, java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE)) {
            ch.lock();   // released as the channel closes
            // looking at the lock in this JVM never lets it go: a channel closed to look would free it for the
            // command below, which would then start a server that serves (#1215)
            assertTrue(org.fornax4j.api.internal.ServerLock.held(lock));
            Run run = fornax("server", "--port", "0", "--detach", "--wait", "1");
            assertEquals(Server.ALREADY_RUNNING, run.code(), run::toString);
            assertTrue(run.err().contains("a Fornax4j server is starting: one holds "), run::toString);
            assertTrue(run.err().contains("server.lock but hasn't served within 1 s; nothing is started"),
                    run::toString);
            assertEquals("", run.out());
            assertFalse(Files.readString(hostDir.resolve(Detach.LOG_NAME)).contains("fornax server --detach"),
                    "no child started");
        }
    }

    /**
     * A server holding the lock that lets it go without serving, late in the wait: the child then started has what is
     * left of {@code --wait}, not a whole one more, so the command still ends within its wait (#1215). Timed from
     * events rather than from the command's start, so a slow JVM start on a loaded machine doesn't change it: the lock
     * is let go 4 s after the command first looks again at the busy server inside its wait (its second request, the
     * first being its look before the wait began), and the child's start is the stand-in's own mark. Of an 8 s wait,
     * the child then has 4 s at most; a whole wait of its own would be 8 s at least.
     */
    @Test
    void aLockLetGoLateInTheWaitLeavesTheChildOnlyWhatIsLeftOfIt() throws Exception {
        Path begun = tmp.resolve("child-begun");
        Path slow = Files.writeString(tmp.resolve("slow-fornax"), "#!/bin/sh\n: > '" + begun + "'\nexec sleep 60\n");
        try (var busy = new BusyServer(Integer.MAX_VALUE)) {
            var letGo = Thread.ofVirtual().start(() -> {
                try {
                    while (busy.requests.get() < 2) Thread.sleep(10);
                    Thread.sleep(4000);
                    busy.lock.close();   // let go without serving: as a server that failed to start
                    Files.deleteIfExists(busy.file);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Run run = fornaxThrough(slow, "server", "--port", "0", "--detach", "--wait", "8");
            long ended = System.currentTimeMillis();
            letGo.interrupt();   // still waiting only if the command ended without looking again: it fails, not hangs
            letGo.join();
            assertEquals(Detach.STILL_STARTING, run.code(), run::toString);
            long childHad = ended - Files.getLastModifiedTime(begun).toMillis();
            assertTrue(childHad < 7000, () -> "the child had " + childHad + " ms\n" + run);
        }
    }

    /**
     * A stand-in for a server running for the data directory, as another process sees it: this JVM holds the data
     * directory's lock and is the pid its server.json names, and an HTTP server on loopback answers discovery's
     * challenge for the file's token, the first {@code slow} times past discovery's 2 seconds (3 s), as a server busy
     * loading a model does, then at once. Records how many requests came, and whether any carried a token.
     */
    final class BusyServer implements AutoCloseable {
        static final String TOKEN = "kM3vQ7zT1pXbN4wR8sYcD2fH6jL0aE5gU9iO3kP7mVw";
        final com.sun.net.httpserver.HttpServer http;
        final java.util.concurrent.atomic.AtomicBoolean tokenSent = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        final java.nio.channels.FileChannel lock;
        final Path file = ServerDiscovery.file(data().toAbsolutePath());
        final String json;

        BusyServer(int slow) throws Exception {
            var slowLeft = new java.util.concurrent.atomic.AtomicInteger(slow);
            http = com.sun.net.httpserver.HttpServer.create(
                    new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
            http.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
            http.createContext("/", ex -> {
                try (ex) {
                    requests.incrementAndGet();
                    if (ex.getRequestHeaders().containsKey("Authorization")) tokenSent.set(true);
                    if (slowLeft.getAndUpdate(n -> Math.max(0, n - 1)) > 0) Thread.sleep(3000);
                    String challenge = ex.getRequestHeaders().getFirst("X-Desk-Challenge");
                    if (challenge != null && challenge.length() > 23)
                        ex.getResponseHeaders().set("X-Desk-Attestation", mac(TOKEN, "fornax-attest.v1.",
                                challenge.substring(0, 22)));
                    ex.sendResponseHeaders(200, -1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            http.start();
            Path hostDir = Detach.log(ServerDiscovery.hostDir(data().toAbsolutePath())).getParent();
            int port = http.getAddress().getPort();
            json = "{\"format\": 1, \"url\": \"http://127.0.0.1:" + port + "\", \"port\": " + port + ", \"pid\": "
                    + ProcessHandle.current().pid() + ", \"version\": \"0.4.5\", \"token\": \"" + TOKEN
                    + "\", \"started\": \"2026-12-18T05:12:09Z\"}";
            lock = java.nio.channels.FileChannel.open(hostDir.toRealPath().resolve("server.lock"),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
            lock.lock();
            Files.writeString(file, json);
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }

        String url() { return "http://127.0.0.1:" + http.getAddress().getPort(); }

        /** Whether a {@code fornax server --detach} began a start: its line in the server's log. */
        boolean startBegun() throws java.io.IOException {
            Path log = ServerDiscovery.hostDir(data().toAbsolutePath()).resolve(Detach.LOG_NAME);
            return Files.readString(log).contains("fornax server --detach");
        }

        @Override public void close() throws java.io.IOException {
            try {
                lock.close();
                Files.deleteIfExists(file);   // it names this JVM, which stopServers mustn't stop
            } finally {
                started.removeIf(pid -> pid == ProcessHandle.current().pid());
                http.stop(0);
            }
        }
    }

    /**
     * A server running for the data directory, holding its lock, its server.json in place, that stays too busy to
     * prove its token within discovery's 2 seconds (#1215): this command doesn't take it for none, so starts no child
     * (which would only wait on the lock, then exit 3), and when its wait passes exits 3 saying it is running but busy.
     * Its server.json is left as it is, and it is never sent the token.
     */
    @Test
    void aServerTooBusyToProveItselfIsWaitedForAndNoChildStarted() throws Exception {
        try (var busy = new BusyServer(Integer.MAX_VALUE)) {
            Run run = fornax("server", "--port", "0", "--detach", "--wait", "1");
            assertEquals(Server.ALREADY_RUNNING, run.code(), run::toString);
            assertTrue(run.err().contains("a Fornax4j server is already running at " + busy.url() + " (pid "
                    + ProcessHandle.current().pid() + "), but is busy: it didn't answer within 1 s"), run::toString);
            assertEquals("", run.out(), "no server named as serving");
            assertFalse(busy.startBegun(), "no child started");
            assertEquals(busy.json, Files.readString(busy.file), "the running server's server.json is left as it was");
            assertFalse(busy.tokenSent.get(), "the token never goes to a server that hasn't proved it holds it");
        }
    }

    /** The same server, answering in time once more: named as the one running, exit 3, and still no child started. */
    @Test
    void aBusyServerThatAnswersAgainIsNamedAsRunning() throws Exception {
        try (var busy = new BusyServer(1)) {
            Run run = fornax("server", "--port", "0", "--detach", "--wait", "60");
            assertEquals(Server.ALREADY_RUNNING, run.code(), run::toString);
            assertTrue(run.err().contains("a Fornax4j server is already running at " + busy.url() + " (pid "
                    + ProcessHandle.current().pid() + ")"), run::toString);
            assertFalse(run.err().contains("busy"), run::toString);
            assertFalse(busy.startBegun(), "no child started");
            assertFalse(busy.tokenSent.get());
        }
    }

    /** base64url(HMAC-SHA256(SHA-256(token), label + nonce)), unpadded: the attestation, as a server makes it. */
    static String mac(String token, String label, String nonce) throws java.io.IOException {
        try {
            byte[] key = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            var hmac = javax.crypto.Mac.getInstance("HmacSHA256");
            hmac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                    hmac.doFinal((label + nonce).getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.GeneralSecurityException e) {
            throw new java.io.IOException(e);
        }
    }

    @Test
    void windowsRefusesIt() {
        Args a = Args.parse(List.of("--detach"), Server.OPTIONS, Server.FLAGS);
        var e = assertThrows(Main.Failure.class, () -> Detach.check(a, "Windows 11"));
        assertTrue(e.getMessage().contains("isn't available on Windows yet"), e.getMessage());
        assertEquals(1, e.code);
        Detach.check(a, "Linux");
        Detach.check(a, "Mac OS X");
        assertThrows(UsageException.class, () -> Detach.check(Args.parse(List.of("--detach", "--no-discovery"),
                Server.OPTIONS, Server.FLAGS), "Windows 11"));   // a usage mistake anywhere comes first
    }

    @Test
    void throughALauncherTheChildIsTheLauncherWithTheServersOptions() throws Exception {
        Path launcher = Files.writeString(tmp.resolve("fornax"), "#!/bin/sh\n");
        Args a = Args.parse(List.of("--port", "0", "--detach", "--wait", "9", "--api-key", "k"), Server.OPTIONS,
                Server.FLAGS, Server.SHORT);
        assertNull(Detach.launcher(launcher.toString()), "not executable");
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"));
        assertEquals(launcher, Detach.launcher(launcher.toString()));
        assertNull(Detach.launcher(tmp.resolve("gone").toString()));
        assertNull(Detach.launcher("fornax"), "relative: the child may not be where this started");
        assertNull(Detach.launcher(null));
        List<String> cmd = Detach.command(a, launcher);
        assertTrue(cmd.get(0).endsWith("/nohup"), cmd.toString());
        assertEquals(List.of(launcher.toString(), "server", "--port=0"), cmd.subList(1, cmd.size()));
        // without one, this JVM's own command line, its child property on it
        List<String> own = Detach.command(a, null);
        assertTrue(own.contains("-D" + Detach.CHILD_PROPERTY + "=true"), own.toString());
        assertEquals(Main.class.getName(), own.get(own.size() - 3));
    }

    @Test
    void theChildsEnvironmentTellsTheLauncherItIsTheChild() {
        var env = new java.util.HashMap<>(java.util.Map.of("JAVA_OPTS", "-Xmx2g", "FORNAX_OPTS", "-Dx=1",
                "FORNAX_JAVA", "/j/bin/java", "FORNAX_CLI_LIB", "/lib", "JAVA_TOOL_OPTIONS", "-agentlib:jdwp",
                "_JAVA_OPTIONS", "-Dy", "JDK_JAVA_OPTIONS", "-Dz", Detach.CHILD_ENV, "1"));
        Detach.environment(env, Path.of("/l/fornax"), Path.of("/d"), "sk-k", null);
        assertEquals(java.util.Map.of("JAVA_OPTS", "-Xmx2g", "FORNAX_OPTS", "-Dx=1", "FORNAX_JAVA", "/j/bin/java",
                "FORNAX_CLI_LIB", "/lib", Detach.CHILD_ENV, "1", ServerDiscovery.DATA_DIR_ENV, "/d",
                "FORNAX_API_KEY", "sk-k"), env);
        // not through a launcher, the property on the command line says it, and a stray variable is dropped
        env.put(Detach.CHILD_ENV, "1");
        Detach.environment(env, null, Path.of("/d"), null, null);
        assertFalse(env.containsKey(Detach.CHILD_ENV));
    }

    /**
     * The shared server's child is given the account's model cache (#1261), as HF_HOME, in place of this command's
     * HF_HOME and HF_HUB_CACHE, and none of its token, HF_ENDPOINT, HF_HUB_OFFLINE or FORNAX_MODEL_DIRS; a server of a
     * data directory of its own keeps this command's.
     */
    @Test
    void theSharedServersChildIsGivenTheAccountsCache() {   // and no token of the caller's (#1261)
        var shared = new org.fornax4j.api.SharedLocations(Path.of("/home/jb/.local/share/fornax/server"), "the default",
                Path.of("/home/jb/.cache/huggingface"), "the default", java.util.List.of(), "the default");
        var callers = java.util.Map.of("HF_HOME", "/sandbox/hf", "HF_HUB_CACHE", "/sandbox/hub", "HF_TOKEN", "hf_app",
                "HF_ENDPOINT", "https://mirror.example", "HF_HUB_OFFLINE", "1", "FORNAX_MODEL_DIRS", "/sandbox/comfy",
                "VK_ICD_FILENAMES", "/sandbox/icd.json");   // driver-environment's alone (#1276)
        var env = new java.util.HashMap<>(callers);
        env.put("HOME", "/sandbox");
        Detach.environment(env, null, shared.dataDir(), null, shared);
        // HOME the account's, never this command's (#1276), but on Windows
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        String home = windows ? "/sandbox" : org.fornax4j.api.internal.AccountHome.home();
        assertEquals(java.util.Map.of("HF_HOME", "/home/jb/.cache/huggingface", "HOME", home,
                ServerDiscovery.DATA_DIR_ENV, shared.dataDir().toString()), env);
        // only what the allowlist passes (#1261): nothing that picks what the launcher runs or moves the server's places;
        // but this command's own key and keys file, its options, which the server would otherwise start without
        var picks = java.util.Map.of("FORNAX_JAVA", "/j/bin/java", "FORNAX_CLI_LIB", "/lib", "JAVA_OPTS", "-Xmx2g",
                "FORNAX_OPTS", "-Dx=1", "XDG_DATA_HOME", "/sandbox/data", "FORNAX_HOME", "/sandbox/fornax",
                "FORNAX_API_KEY", "sk-env", Keys.ENV, "/keys", "PATH", "/usr/bin");
        var allowed = new java.util.HashMap<>(picks);
        Detach.environment(allowed, Path.of("/l/fornax"), shared.dataDir(), null, shared);
        var want = new java.util.HashMap<>(java.util.Map.of("HF_HOME", "/home/jb/.cache/huggingface", "PATH",
                "/usr/bin", "FORNAX_API_KEY", "sk-env", Keys.ENV, "/keys", Detach.CHILD_ENV, "1",
                ServerDiscovery.DATA_DIR_ENV, shared.dataDir().toString()));
        if (!windows) want.put("HOME", home);   // given though this command had none
        assertEquals(want, allowed);
        var own = new java.util.HashMap<>(callers);
        Detach.environment(own, null, Path.of("/d"), null, null);
        var kept = new java.util.HashMap<>(callers);
        kept.put(ServerDiscovery.DATA_DIR_ENV, "/d");
        assertEquals(kept, own, "a server of its own keeps the caller's token, Hub and model folders");
        var ownHome = new java.util.HashMap<>(java.util.Map.of("HOME", "/sandbox"));
        Detach.environment(ownHome, null, Path.of("/d"), null, null);
        assertEquals("/sandbox", ownHome.get("HOME"), "and its HOME");
    }

    /**
     * Through the shipped launcher, whose Java no installer wrote in (as install.sh before 0.4.9 left it), the shared
     * server's child keeps this command's JAVA_HOME, where that launcher finds Java; through one with its Java written
     * in, or none, it doesn't (#1261).
     */
    @Test
    void theSharedServersChildKeepsJavaHomeOnlyForALauncherWithNoJavaWrittenIn() throws Exception {
        var shared = new org.fornax4j.api.SharedLocations(Path.of("/home/jb/.local/share/fornax/server"), "the default",
                Path.of("/home/jb/.cache/huggingface"), "the default", java.util.List.of(), "the default");
        Path shipped = LauncherTest.install().resolve("bin/fornax").toAbsolutePath();
        Path rendered = Files.writeString(tmp.resolve("fornax"), Files.readString(shipped)
                .replace("'@FORNAX_JAVA@'", "'/opt/jdk/bin/java'"));
        var env = new java.util.HashMap<>(java.util.Map.of("JAVA_HOME", "/jdk", "PATH", "/usr/bin"));
        Detach.environment(env, shipped, shared.dataDir(), null, shared);
        assertEquals("/jdk", env.get("JAVA_HOME"), env.toString());
        for (Path through : java.util.Arrays.asList(rendered, null)) {
            var other = new java.util.HashMap<>(java.util.Map.of("JAVA_HOME", "/jdk", "PATH", "/usr/bin"));
            Detach.environment(other, through, shared.dataDir(), null, shared);
            assertFalse(other.containsKey("JAVA_HOME"), through + " " + other);
        }
    }

    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "read from /proc")
    void throughTheShippedLauncherTheChildTakesItsOptionsFromTheEnvironment() throws Exception {
        // bin/fornax as installed, reached through a link on PATH: the child is started through it again
        Path shipped = LauncherTest.install().resolve("bin/fornax").toAbsolutePath();
        Path onPath = Files.createDirectories(tmp.resolve("bin")).resolve("fornax");
        Files.createSymbolicLink(onPath, shipped);
        var pb = ChildJvm.builder(tmp);
        pb.command().clear();
        pb.command().addAll(List.of(onPath.toString(), "server", "--port", "0", "--detach"));
        pb.environment().keySet().removeAll(List.of("FORNAX_JAVA", "FORNAX_CLI_LIB", "FORNAX_OPTS",
                Detach.CHILD_ENV));
        pb.environment().put("JAVA_HOME", Path.of(System.getProperty("java.home")).toString());
        pb.environment().put("JAVA_OPTS", "-Dfornax.detach.test=from-env " + SESSION);
        Run run = finish(pb);
        assertEquals(0, run.code(), run::toString);
        long pid = ServerDiscovery.find(data()).orElseThrow(() -> new AssertionError(run)).pid();
        List<String> cmdline = List.of(Files.readString(Path.of("/proc", Long.toString(pid), "cmdline")).split("\0"));
        assertTrue(cmdline.contains("-Dfornax.detach.test=from-env"), cmdline.toString());
        assertTrue(cmdline.contains("-D" + Detach.LAUNCHER_PROPERTY + "=" + shipped.toRealPath()), cmdline.toString());
        assertTrue(cmdline.contains("-D" + Detach.CHILD_PROPERTY + "=true"), cmdline.toString());
        List<String> env = List.of(Files.readString(Path.of("/proc", Long.toString(pid), "environ")).split("\0"));
        assertTrue(env.contains("JAVA_OPTS=-Dfornax.detach.test=from-env " + SESSION), "inherited unchanged");
        assertTrue(env.stream().noneMatch(e -> e.startsWith(Detach.CHILD_ENV + "=")), "the launcher unset it");
        assertEquals(pid, session(pid), "it leads a session of its own");
    }

    @Test
    void theChildIsGivenTheSameJvmOptionsAndOptionsButNoKeyOnItsCommandLine() {
        String main = Main.class.getName();
        assertEquals(List.of("--enable-native-access=ALL-UNNAMED", "-Xmx2g", "-Dx=1"), Detach.jvmOptions(List.of(
                "--enable-native-access=ALL-UNNAMED", "-Xmx2g", "-cp", "lib/*", "-Dx=1", "--class-path=b", main,
                "server", "--detach"), main));
        assertEquals(List.of("--enable-native-access=ALL-UNNAMED"),
                Detach.jvmOptions(List.of("-jar", "fornax.jar"), main));
        assertEquals(List.of("--enable-native-access=ALL-UNNAMED"), Detach.jvmOptions(List.of(), main));
        Args a = Args.parse(List.of("-m", "qwen3-4b", "--model=bge-m3", "--api-key", "secret", "--data-dir", "/d",
                "--port", "0", "--detach", "--warm-up"), Server.OPTIONS, Server.FLAGS, Server.SHORT);
        List<String> args = Detach.serverArgs(a);
        assertEquals(List.of("server", "--model=qwen3-4b", "--model=bge-m3", "--port=0", "--warm-up"), args);
        assertEquals(Set.copyOf(a.flags()), Set.of("detach", "warm-up"));
        // what the child parses is what was given, but for what goes in its environment
        Args child = Args.parse(args.subList(1, args.size()), Server.OPTIONS, Server.FLAGS, Server.SHORT);
        assertEquals(List.of("qwen3-4b", "bge-m3"), child.all("model"));
        assertFalse(child.has("detach"));
        assertNull(child.option("api-key", null));
        // a value that looks like an option is a value, kept, as --name=value; and the key's other form is dropped too
        Args odd = Args.parse(List.of("--host", "--detach", "--api-key=secret", "--data-dir=/d", "-m", "a b",
                "--detach"), Server.OPTIONS, Server.FLAGS, Server.SHORT);
        assertEquals(List.of("server", "--host=--detach", "--model=a b"), Detach.serverArgs(odd));
    }

    /**
     * A server started without a launcher (#1404), as a launcher of a version from before {@link
     * Detach#LAUNCHER_PROPERTY} starts {@code server --detach}, is given the natives this command runs on as
     * {@code -Dfornax.library.path} on its command line: a Studio-style install (its jars in
     * {@code server/fornax-cli/lib}, its natives as the folder {@code server/native}, no natives jar), which names the
     * folder to that launcher as {@code FORNAX_LIBRARY_PATH}, starts a server that finds them, though the shared
     * server's environment never takes that variable. One started through a launcher is given none: the launcher picks
     * its natives again.
     */
    @Test
    void aServerStartedWithoutALauncherIsGivenTheNativesThisCommandRunsOn() {
        String main = Main.class.getName();
        Path jre = Path.of("/opt/Fornax Studio/resources/server/jre/bin/java");
        String lib = "/opt/Fornax Studio/resources/server/fornax-cli/lib";
        String natives = "/opt/Fornax Studio/resources/server/native";
        String cp = lib + "/fornax-cli-0.4.9.jar" + java.io.File.pathSeparator + lib + "/fornax-llama-0.4.9.jar";
        Args a = Args.parse(List.of("--detach"), Server.OPTIONS, Server.FLAGS, Server.SHORT);
        // the old launcher's line: no -Dfornax.launcher, the natives in FORNAX_LIBRARY_PATH
        List<String> argv = List.of("--enable-native-access=ALL-UNNAMED", "-cp", lib + "/*", main, "server", "--detach");
        assertEquals(List.of(jre.toString(), "--enable-native-access=ALL-UNNAMED",
                "-Dfornax.library.path=" + natives, "-D" + Detach.CHILD_PROPERTY + "=true", "-cp", cp, main, "server"),
                Detach.serverCommand(a, null, jre, argv, cp, List.of(natives)));
        // a natives jar on the class path, and no folder: nothing added
        assertTrue(Detach.serverCommand(a, null, jre, argv, cp, List.of()).stream()
                .noneMatch(o -> o.startsWith(Detach.LIBRARY_PATH_OPTION)));
        // the property and the variable both, in this JVM's search order, as one option in place of the property's own
        List<String> both = Detach.serverCommand(a, null, jre, List.of("-Dfornax.library.path=/a", "-Xmx2g", main,
                "server"), cp, List.of("/a", "/b"));
        assertEquals(List.of("-Dfornax.library.path=/a" + java.io.File.pathSeparator + "/b"), both.stream()
                .filter(o -> o.startsWith(Detach.LIBRARY_PATH_OPTION)).toList());
        assertTrue(both.contains("-Xmx2g"), both.toString());
        // through a launcher, the launcher's own
        assertEquals(List.of("/usr/bin/fornax", "server"),
                Detach.serverCommand(a, Path.of("/usr/bin/fornax"), jre, argv, cp, List.of(natives)));
        // and the shared server's environment still drops the variable: the command line alone carries them
        var shared = new org.fornax4j.api.SharedLocations(Path.of("/home/jb/.local/share/fornax/server"), "the default",
                Path.of("/home/jb/.cache/huggingface"), "the default", java.util.List.of(), "the default");
        var env = new java.util.HashMap<>(java.util.Map.of("FORNAX_LIBRARY_PATH", natives, "PATH", "/usr/bin"));
        Detach.environment(env, null, shared.dataDir(), null, shared);
        assertFalse(env.containsKey("FORNAX_LIBRARY_PATH"), env.toString());
    }

    @Test
    void theTailIsThisStartsLastLines() throws Exception {
        Path log = tmp.resolve("log");
        Files.writeString(log, "old\n");
        long from = Files.size(log);
        Files.writeString(log, "a\nb\nc\n", java.nio.file.StandardOpenOption.APPEND);
        assertEquals("b\nc", Detach.tail(log, from, 2));
        assertEquals("a\nb\nc", Detach.tail(log, from, 20));
        // cut short since, as a log rotated in between is: all it has now is this start's
        Files.writeString(log, "d\n");
        assertEquals("d", Detach.tail(log, from + 100, 20));
    }

    @Test
    void theTestOnlyPropertiesAreClearedAtInitSoNoWorkerIsGivenThem() {
        // a worker JVM is given every fornax.* property this JVM still has (Worker)
        System.setProperty(DetachRoute.ROUTE_PROPERTY, "session");
        System.setProperty(DetachRoute.LINE_PROPERTY, "0.0");
        try {
            Detach.init();
            assertNull(System.getProperty(DetachRoute.ROUTE_PROPERTY));
            assertNull(System.getProperty(DetachRoute.LINE_PROPERTY));
        } finally {
            System.clearProperty(DetachRoute.ROUTE_PROPERTY);
            System.clearProperty(DetachRoute.LINE_PROPERTY);
            Detach.init();   // unset again, as this JVM had them
        }
    }

    /**
     * How the server says it was installed ({@code GET /v1/info}'s {@code installed}): the record's installer when the
     * install record names this very launcher, by any link to it; unknown (null) with no launcher, no record, a record
     * naming another launcher, one with no installer, or one others could change.
     */
    @Test
    void installedIsTheRecordsWhenItNamesThisLauncher() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path versions = Files.createDirectories(home.resolve(".local/share/fornax"));
        Path self = Files.createDirectories(versions.resolve("fornax-cli-0.4.7/bin")).resolve("fornax");
        Files.writeString(self, "#!/bin/sh\n");
        Files.setPosixFilePermissions(self, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.createSymbolicLink(versions.resolve("current"), versions.resolve("fornax-cli-0.4.7"));
        java.util.function.Function<String, String> noVars = name -> null;
        String os = System.getProperty("os.name");
        assertNull(Detach.installedBy(self.toString(), noVars, os, home.toString()), "no record");

        Path record = versions.resolve("install.json");
        Files.writeString(record, "{\"format\": 1, \"launcher\": \"" + self + "\", \"version\": \"0.4.7\", "
                + "\"installedBy\": \"install.sh\"}");
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals("install.sh", Detach.installedBy(self.toString(), noVars, os, home.toString()));
        assertEquals("install.sh", Detach.installedBy(versions.resolve("current/bin/fornax").toString(), noVars, os,
                home.toString()), "the same file, through current");
        assertNull(Detach.installedBy(null, noVars, os, home.toString()), "no launcher: not run through bin/fornax");
        assertNull(Detach.installedBy(self.toString(), noVars, "Windows 11", home.toString()), "no record on Windows");

        Path other = Files.createDirectories(tmp.resolve("app/bin")).resolve("fornax");
        Files.copy(self, other, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
        assertTrue(Files.isExecutable(other));
        assertNull(Detach.installedBy(other.toString(), noVars, os, home.toString()), "another launcher, though alike");
        assertEquals("install.sh", Detach.installedBy(self.toString(),
                name -> name.equals("FORNAX_HOME") ? versions.toString() : null, os, tmp.toString()),
                "a record in FORNAX_HOME, where install.sh up to 0.4.8 wrote it, with none in the account's home");
        assertEquals("install.sh", Detach.installedBy(self.toString(),
                name -> name.equals("FORNAX_HOME") ? tmp.resolve("elsewhere").toString() : null, os, home.toString()),
                "the account's record, whatever FORNAX_HOME says (#1261)");

        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-rw-rw-"));
        assertNull(Detach.installedBy(self.toString(), noVars, os, home.toString()), "others could change it");
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-r--r--"));
        Files.writeString(record, "{\"format\": 1, \"launcher\": \"" + self + "\"}");
        assertNull(Detach.installedBy(self.toString(), noVars, os, home.toString()), "it names no installer");
    }

    /**
     * A server started from the machine's install record (#1457, #1462), which a Linux package writes for all users,
     * says the package manager it names, as one from the account's record says its installer; the account's record
     * comes first, as SharedServer reads them; and one that others could change, or that names another launcher, says
     * nothing.
     */
    @Test
    void installedIsTheMachinesRecordsWhenItNamesThisLauncher() throws Exception {
        Path home = Files.createDirectories(tmp.resolve("home"));
        Path self = Files.createDirectories(tmp.resolve("root/usr/bin")).resolve("fornax");
        Files.writeString(self, "#!/bin/sh\n");
        Files.setPosixFilePermissions(self, PosixFilePermissions.fromString("rwxr-xr-x"));
        java.util.function.Function<String, String> noVars = name -> null;
        String os = "Linux";
        Path machine = Files.createDirectories(tmp.resolve("root/usr/share/fornax4j")).resolve("install.json");
        assertNull(Detach.installedBy(self.toString(), noVars, os, home.toString(), machine), "no record");

        Files.writeString(machine, "{\"format\": 1, \"launcher\": \"" + self + "\", \"version\": \"0.4.14\", "
                + "\"installedBy\": \"dnf\"}");
        Files.setPosixFilePermissions(machine, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals("dnf", Detach.installedBy(self.toString(), noVars, os, home.toString(), machine));
        assertNull(Detach.installedBy(self.toString(), noVars, os, home.toString(), null), "none looked at");

        Path mine = Files.createDirectories(home.resolve(".local/share/fornax/fornax-cli-0.4.14/bin")).resolve("fornax");
        Files.copy(self, mine, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
        Path record = home.resolve(".local/share/fornax/install.json");
        Files.writeString(record, "{\"format\": 1, \"launcher\": \"" + mine + "\", \"installedBy\": \"install.sh\"}");
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals("install.sh", Detach.installedBy(mine.toString(), noVars, os, home.toString(), machine));
        assertEquals("dnf", Detach.installedBy(self.toString(), noVars, os, home.toString(), machine),
                "the account's names another launcher, so the machine's is the one for this");

        Files.setPosixFilePermissions(machine, PosixFilePermissions.fromString("rw-rw-rw-"));
        assertNull(Detach.installedBy(self.toString(), noVars, os, home.toString(), machine), "others could change it");
    }

    /**
     * What {@code Server} asks ({@link Detach#installedBy(java.util.function.Function, String,
     * java.util.function.Supplier)}): the launcher this JVM was started through, and on Linux the machine's record
     * under the tests' stand-in for {@code /} ({@link org.fornax4j.api.internal.AccountHome#systemRoot}), never the
     * real one; none on macOS or Windows, where an app writes the account's record instead (#1462).
     */
    @Test
    void theServerReadsTheMachinesRecordUnderTheStandInForRoot() throws Exception {
        Path self = Files.createDirectories(tmp.resolve("usr/bin")).resolve("fornax");
        Files.writeString(self, "#!/bin/sh\n");
        Files.setPosixFilePermissions(self, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path home = Files.createDirectories(tmp.resolve("home"));
        java.util.function.Function<String, String> noVars = name -> null;
        Path machine = org.fornax4j.api.internal.InstallRecord.machineRecord("Linux",
                org.fornax4j.api.internal.AccountHome.systemRoot());
        assertNotNull(org.fornax4j.api.internal.AccountHome.systemRoot(), "the tests' stand-in for /");
        assertFalse(Files.exists(machine), machine.toString());
        Files.createDirectories(machine.getParent());
        System.setProperty(Detach.LAUNCHER_PROPERTY, self.toString());
        try {
            Detach.init();
            Files.writeString(machine, "{\"format\": 1, \"launcher\": \"" + self + "\", \"installedBy\": \"dnf\"}");
            Files.setPosixFilePermissions(machine, PosixFilePermissions.fromString("rw-r--r--"));
            assertEquals("dnf", Detach.installedBy(noVars, "Linux", home::toString));
            assertNull(Detach.installedBy(noVars, "Mac OS X", home::toString), "no machine's record on macOS");
            assertNull(Detach.installedBy(noVars, "Windows 11", home::toString), "nor on Windows");
        } finally {
            Files.deleteIfExists(machine);
            System.clearProperty(Detach.LAUNCHER_PROPERTY);
            Detach.init();
        }
    }
}
