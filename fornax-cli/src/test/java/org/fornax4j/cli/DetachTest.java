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

    /** A finished {@code fornax args}: its exit code and output (stderr in it). */
    record Run(int code, String out) {}

    /** Runs {@code fornax args} in its own JVM to its end, as an app would, recording the server it names. */
    Run fornax(String... args) throws Exception {
        var pb = ChildJvm.builder(tmp, Main.class.getName());
        pb.command().addAll(List.of(args));
        Process p = pb.start();
        try {
            var out = new StringBuffer();
            Thread reader = ChildJvm.read(p, out, null, new java.util.concurrent.CompletableFuture<>());
            assertTrue(p.waitFor(3, TimeUnit.MINUTES), out::toString);
            assertTrue(reader.join(java.time.Duration.ofSeconds(10)), out::toString);
            ServerDiscovery.read(ServerDiscovery.file(data())).ifPresent(s -> started.add(s.pid()));
            return new Run(p.exitValue(), out.toString());
        } finally {
            // a command that didn't end (a test that timed out) still has its server as a child, before it is killed
            p.descendants().forEach(d -> started.add(d.pid()));
            p.destroyForcibly();
        }
    }

    @Test
    void theServerOutlivesTheCommandThatStartedIt() throws Exception {
        Run run = fornax("server", "--port", "0", "--detach");
        assertEquals(0, run.code(), run.out());
        var s = ServerDiscovery.find(data()).orElseThrow(() -> new AssertionError(run.out()));   // it attests
        Path log = ServerDiscovery.hostDir(data().toAbsolutePath()).resolve(Detach.LOG_NAME);
        assertEquals(List.of("serving at " + s.openAiBase() + " (pid " + s.pid() + "), detached; its log is " + log),
                run.out().lines().toList());
        assertTrue(ProcessHandle.of(s.pid()).map(ProcessHandle::isAlive).orElse(false), run.out());
        // the command has ended (fornax waited for it) and the server still answers
        Thread.sleep(500);
        assertEquals(s.pid(), ServerDiscovery.find(data()).orElseThrow().pid());
    }

    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "read from /proc")
    void itRunsInASessionOfItsOwnWithStdinFromDevNull() throws Exception {
        Run run = fornax("server", "--port", "0", "--detach");
        assertEquals(0, run.code(), run.out());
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
        assertEquals(0, first.code(), first.out());
        var s = ServerDiscovery.find(data()).orElseThrow();
        Run second = fornax("server", "--port", "0", "--detach");
        assertEquals(Server.ALREADY_RUNNING, second.code(), second.out());
        String named = "a Fornax4j server is already running at " + s.url() + " (pid " + s.pid() + ")";
        assertTrue(second.out().contains(named), second.out());
        assertEquals(s.pid(), ServerDiscovery.find(data()).orElseThrow().pid());   // the first is untouched
    }

    @Test
    void theLogIsOwnerOnlyAndAppendedTo() throws Exception {
        Path hostDir = ServerDiscovery.hostDir(data().toAbsolutePath());
        Files.createDirectories(hostDir);
        Path log = hostDir.resolve(Detach.LOG_NAME);
        Files.writeString(log, "an earlier server's line\n");
        Files.setPosixFilePermissions(log, PosixFilePermissions.fromString("rw-r--r--"));
        Run run = fornax("server", "--port", "0", "--detach");
        assertEquals(0, run.code(), run.out());
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(log));
        String text = Files.readString(log);
        assertTrue(text.startsWith("an earlier server's line\n"), text);
        assertTrue(text.contains("serving an OpenAI-compatible API"), text);   // the server's own output
    }

    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "read from /proc")
    void theKeyReachesTheServerThroughItsEnvironmentNotItsCommandLine() throws Exception {
        String key = "detach-test-key-1188";
        Run run = fornax("server", "--port", "0", "--detach", "--api-key=" + key, "--data-dir", data().toString());
        assertEquals(0, run.code(), run.out());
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
        assertNotEquals(0, run.code(), run.out());
        assertTrue(run.out().contains("before serving; the end of its log"), run.out());
        assertTrue(run.out().contains(keys.toString()), run.out());   // the server's own reason, from the log
        assertTrue(ServerDiscovery.find(data()).isEmpty(), run.out());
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
    void aHostTheServerWritesNoDiscoveryFileForIsRefused() throws Exception {
        // it would serve, but this command would wait for a server.json that never comes
        assertEquals(2, run("server", "--detach", "--host", "127.0.0.2", "--data-dir", data().toString()));
        assertTrue(err.toString().contains("--detach needs the discovery file, which a server on --host 127.0.0.2"),
                err.toString());
        assertFalse(Files.exists(data()));
        for (String host : List.of("127.0.0.1", "::1", "0.0.0.0"))
            Detach.checkHost(host, java.net.InetAddress.getByName(host));
    }

    @Test
    void aChildThatFindsTheDataDirectoryLockedSaysSoWithItsCode() throws Exception {
        // a server holding the lock, still starting so no server.json yet: the child waits for it, then exits 3
        Path hostDir = Detach.log(ServerDiscovery.hostDir(data().toAbsolutePath())).getParent();
        try (var ch = java.nio.channels.FileChannel.open(hostDir.toRealPath().resolve("server.lock"),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            ch.lock();   // released as the channel closes
            Run run = fornax("server", "--port", "0", "--detach");
            assertEquals(Server.ALREADY_RUNNING, run.code(), run.out());
            assertTrue(run.out().contains("exited with code 3 before serving; the end of its log"), run.out());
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

    @Test
    void theTailIsThisStartsLastLines() throws Exception {
        Path log = tmp.resolve("log");
        Files.writeString(log, "old\n");
        long from = Files.size(log);
        Files.writeString(log, "a\nb\nc\n", java.nio.file.StandardOpenOption.APPEND);
        assertEquals("b\nc", Detach.tail(log, from, 2));
        assertEquals("a\nb\nc", Detach.tail(log, from, 20));
    }
}
