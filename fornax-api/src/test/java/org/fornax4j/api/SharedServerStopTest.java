package org.fornax4j.api;

import com.sun.net.httpserver.HttpServer;
import org.fornax4j.api.SharedServer.Environment;
import org.fornax4j.api.SharedServer.Options;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.api.SharedServer.StopResult.Outcome;
import org.fornax4j.api.internal.ServerLock;
import org.fornax4j.api.internal.ServiceManager;
import org.fornax4j.api.internal.ServiceManager.Done;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link SharedServer#stop} with no real server, so no test can reach the user's own: a stand-in for the server's
 * process (a {@code sleep} this test starts, whose pid the {@code server.json} names), an HTTP server that attests for
 * the file's token as the real one does, and a stand-in service manager ({@link Host}) that records what it is asked
 * and never runs systemctl or launchctl. Each data directory is under tmp. fornax-cli's DetachTest stops a real
 * {@code fornax server --detach}.
 */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "the stand-in process is sleep")
class SharedServerStopTest {
    @TempDir Path tmp;
    HttpServer server;
    int port;
    /** The token the stand-in attests for: the file's, or another, as a program that isn't the server would. */
    volatile String attests = ServerDiscoveryTest.TOKEN;
    /** The processes started, each stopped after the test. */
    final List<Process> started = new ArrayList<>();

    @BeforeEach void serve() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", ex -> {
            String challenge = ex.getRequestHeaders().getFirst("X-Desk-Challenge");
            if (ex.getRequestURI().getPath().equals("/health") && challenge != null && challenge.length() > 23) {
                String nonce = challenge.substring(0, 22);
                if (ServerDiscoveryTest.mac(attests, "fornax-challenge.v1.", nonce).equals(challenge.substring(23)))
                    ex.getResponseHeaders().set("X-Desk-Attestation",
                            ServerDiscoveryTest.mac(attests, "fornax-attest.v1.", nonce));
            }
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        port = server.getAddress().getPort();
        Files.createDirectories(ServerDiscovery.hostDir(data()),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    @AfterEach void stopAll() throws InterruptedException {
        server.stop(0);
        for (Process p : started) p.destroyForcibly().waitFor();
    }

    Path data() { return tmp.resolve("data"); }

    Path file() { return ServerDiscovery.file(data()); }

    /** A stand-in for the server's process: a sleep, which SIGTERM ends. */
    Process process() throws IOException {
        Process p = new ProcessBuilder("sleep", "300").start();
        started.add(p);
        return p;
    }

    /** {@code p}'s {@code server.json}, naming the stand-in's URL, as a server writes it. */
    void listed(Process p) throws IOException {
        ServerDiscoveryTest.ownerOnly(file(), ServerDiscoveryTest.file("http://127.0.0.1:" + port, port, p.pid(), ""));
    }

    /** As a server does as it stops: its {@code server.json} deleted once its process has gone. */
    void withdrawnOnExit(Process p) {
        p.onExit().thenRun(() -> {
            try { Files.deleteIfExists(file()); }
            catch (IOException ignored) { /* the test then says it was left */ }
        });
    }

    StopResult stop(String os, Host h) { return stop(os, h, Duration.ofSeconds(10)); }

    StopResult stop(String os, Host h, Duration timeout) {
        var env = new Environment(Map.of(), os, tmp.resolve("home").toString(), tmp.resolve("etc"));
        return SharedServerStop.stop(Options.builder().dataDir(data()).timeout(timeout).build(), env, h);
    }

    /** A stand-in service manager: what it is asked, in order, and what it answers. */
    static final class Host implements ServiceManager.Host {
        final List<List<String>> asked = new CopyOnWriteArrayList<>();
        final Set<Path> executables = new HashSet<>();
        String cgroup = "";
        Function<List<String>, Done> answers = c -> new Done(1, "");

        @Override public Done run(List<String> cmd) {
            asked.add(cmd);
            return answers.apply(cmd);
        }

        @Override public boolean isExecutable(Path p) { return executables.contains(p); }

        @Override public String cgroup(long pid) { return cgroup; }

        @Override public int uid() { return 1000; }
    }

    @Test void noServerIsNotRunning() {
        var h = new Host();
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.NOT_RUNNING, r.outcome(), r.reason());
        assertEquals(0, r.pid());
        assertEquals("no Fornax4j server is running for " + data().toAbsolutePath(), r.reason());
        assertTrue(r.gone());
        assertEquals(List.of(), h.asked);
    }

    /**
     * A server.json naming a live process that isn't the server (a crashed server's pid given to another process), whose
     * port answers for another token: it can't prove it, so it is left alone, running, its file in place.
     */
    @Test void aPidThatIsntTheServerIsLeftAlone() throws Exception {
        Process other = process();
        listed(other);
        attests = ServerDiscoveryTest.TOKEN.replace('k', 'q');
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
        h.executables.add(Path.of("/usr/bin/systemctl"));
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.NOT_RUNNING, r.outcome(), r.reason());
        assertEquals("no Fornax4j server is running for " + data().toAbsolutePath() + "; its server.json names pid "
                + other.pid() + ", which didn't prove it is the server, so it was left alone", r.reason());
        assertFalse(other.waitFor(1, TimeUnit.SECONDS), "never signalled");
        assertTrue(Files.exists(file()), "its file is left as it is");
        assertEquals(List.of(), h.asked, "nothing asked of the service manager");
    }

    @Test void aServerOfNoUnitIsSentSigterm() throws Exception {
        Process p = process();
        listed(p);
        withdrawnOnExit(p);
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/app-ghostty.scope\n";   // a terminal's, say
        h.executables.add(Path.of("/usr/bin/systemctl"));
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertEquals(p.pid(), r.pid());
        assertEquals("stopped the Fornax4j server at http://127.0.0.1:" + port + " (pid " + p.pid() + ") by SIGTERM",
                r.reason());
        assertTrue(p.waitFor(5, TimeUnit.SECONDS));
        assertEquals(143, p.exitValue(), "SIGTERM: 128 + 15");
        assertEquals(List.of(), h.asked);
        assertFalse(Files.exists(file()));
    }

    @Test void aServerFileLeftBehindIsSaid() throws Exception {
        Process p = process();
        listed(p);
        StopResult r = stop("Linux", new Host());
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertTrue(r.reason().endsWith("by SIGTERM; it left its server.json behind, which apps pass over and the next "
                + "server replaces"), r.reason());
    }

    /** A server in a Fornax4j unit of the user's systemd: stopped through it, so the unit doesn't start it again. */
    @Test void aServerInTheUserUnitIsStoppedThroughSystemctl() throws Exception {
        Process p = process();
        listed(p);
        withdrawnOnExit(p);
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
        h.executables.add(Path.of("/usr/bin/systemctl"));
        h.answers = c -> {
            p.destroy();   // as the unit's stop does: its main process sent SIGTERM, and waited for
            return new Done(0, "");
        };
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertEquals(List.of(List.of("/usr/bin/systemctl", "--user", "stop", "--no-block", "fornax4j-0.4.service")),
                h.asked);
        assertEquals("stopped the Fornax4j server at http://127.0.0.1:" + port + " (pid " + p.pid() + ") through the "
                + "user unit fornax4j-0.4.service (--user stop --no-block fornax4j-0.4.service)", r.reason());
    }

    @Test void aTransientDetachUnitIsStoppedThroughSystemctlToo() throws Exception {
        Process p = process();
        listed(p);
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4-0123abcd.service\n";
        h.executables.add(Path.of("/bin/systemctl"));
        h.answers = c -> { p.destroy(); return new Done(0, ""); };
        assertEquals(Outcome.STOPPED, stop("Linux", h).outcome());
        assertEquals(List.of(List.of("/bin/systemctl", "--user", "stop", "--no-block",
                "fornax4j-0.4-0123abcd.service")), h.asked);
    }

    @Test void aUnitThatWontStopIsSaidAndNoSignalSent() throws Exception {
        Process p = process();
        listed(p);
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
        h.executables.add(Path.of("/usr/bin/systemctl"));
        h.answers = c -> new Done(1, "Failed to stop fornax4j-0.4.service: Access denied\n");
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertFalse(r.gone());
        assertEquals("/usr/bin/systemctl --user stop --no-block fornax4j-0.4.service exited with code 1: Failed to "
                + "stop fornax4j-0.4.service: Access denied; the Fornax4j server at http://127.0.0.1:" + port + " (pid "
                + p.pid() + ") wasn't stopped", r.reason());
        assertFalse(p.waitFor(1, TimeUnit.SECONDS), "not signalled behind the unit's back");
    }

    @Test void aUnitWithNoSystemctlFallsBackToSigterm() throws Exception {
        Process p = process();
        listed(p);
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertTrue(r.reason().contains(" by SIGTERM"), r.reason());
        assertEquals(List.of(), h.asked);
    }

    /** On macOS, the launchd agent of the server's line whose pid it is: stopped through launchctl. */
    @Test void aServerOfTheLaunchAgentIsStoppedThroughLaunchctl() throws Exception {
        Process p = process();
        listed(p);
        var h = new Host();
        h.executables.add(Path.of("/bin/launchctl"));
        h.answers = c -> {
            if (c.get(1).equals("print"))
                return new Done(0, "gui/1000/org.fornax4j.server-0.4 = {\n\tstate = running\n\tpid = " + p.pid() + "\n"
                        + "\tendpoints = {\n\t\tpid = 1\n\t}\n}\n");
            p.destroy();
            return new Done(0, "");
        };
        StopResult r = stop("Mac OS X", h);
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertEquals(List.of(List.of("/bin/launchctl", "print", "gui/1000/org.fornax4j.server-0.4"),
                List.of("/bin/launchctl", "kill", "SIGTERM", "gui/1000/org.fornax4j.server-0.4")), h.asked);
        assertTrue(r.reason().contains("through the launchd agent org.fornax4j.server-0.4"), r.reason());
    }

    /** An agent whose pid is another's (an old run's, or none): the server isn't the agent's, so it is sent SIGTERM. */
    @Test void aServerThatIsntTheAgentsIsSentSigterm() throws Exception {
        Process p = process();
        listed(p);
        var h = new Host();
        h.executables.add(Path.of("/bin/launchctl"));
        h.answers = c -> new Done(0, "gui/1000/org.fornax4j.server-0.4 = {\n\tstate = not running\n}\n");
        StopResult r = stop("Mac OS X", h);
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertTrue(r.reason().endsWith(" by SIGTERM; it left its server.json behind, which apps pass over and the next "
                + "server replaces"), r.reason());
        assertEquals(1, h.asked.size(), "print only");
    }

    @Test void windowsCantStopOneYet() throws Exception {
        Process p = process();
        listed(p);
        StopResult r = stop("Windows 11", new Host());
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome());
        assertEquals(p.pid(), r.pid());
        assertTrue(r.reason().startsWith("stopping the Fornax4j server at http://127.0.0.1:" + port + " (pid " + p.pid()
                + ") isn't available on Windows yet"), r.reason());
        assertFalse(p.waitFor(1, TimeUnit.SECONDS));
    }

    /** One that doesn't end within the wait: said as not stopped, and nothing more forceful sent. */
    @Test void aServerStillRunningAtTheEndOfTheWaitIsSaid() throws Exception {
        Process p = new ProcessBuilder("sh", "-c", "trap '' TERM; while :; do sleep 1; done").start();
        started.add(p);
        Thread.sleep(300);   // the trap set
        listed(p);
        StopResult r = stop("Linux", new Host(), Duration.ofSeconds(1));
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertTrue(r.reason().endsWith(" was asked to stop by SIGTERM, but hadn't ended within "
                + SharedServerStop.MIN_WAIT.toSeconds() + " s: it may still be finishing a model's load or call, so "
                + "look again soon; nothing more forceful was sent"), r.reason());
        assertTrue(p.isAlive());
    }

    /** Holds the data directory's lock, as a running or starting server does, until the channel is closed. */
    java.nio.channels.FileChannel holdLock() throws IOException {
        var ch = java.nio.channels.FileChannel.open(ServerLock.file(data()), java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE);
        ch.lock();
        return ch;
    }

    /** A server holding the lock, its file naming it, that can't prove itself in time: not stopped, not signalled. */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    @Test void aServerTooBusyToProveItselfIsntStopped() throws Exception {
        Process p = process();
        listed(p);
        attests = ServerDiscoveryTest.TOKEN.replace('k', 'q');   // no proof, as one too busy to answer gives none
        var h = new Host();
        StopResult r;
        try (var lock = holdLock()) {
            r = stop("Linux", h, Duration.ofMillis(500));
        }
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertEquals(p.pid(), r.pid());
        assertTrue(r.reason().contains("didn't prove itself within 1 s, too busy to answer; it wasn't stopped"),
                r.reason());
        assertFalse(p.waitFor(1, TimeUnit.SECONDS), "never signalled");
        assertEquals(List.of(), h.asked);
    }

    /** One still starting, holding the lock with no server.json: not stopped, said as starting. */
    @SuppressWarnings("try")   // the lock is held for the block, not used in it
    @Test void aServerStillStartingIsntStopped() throws Exception {
        StopResult r;
        try (var lock = holdLock()) {
            r = stop("Linux", new Host(), Duration.ofMillis(300));
        }
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertEquals(0, r.pid());
        assertTrue(r.reason().startsWith("a Fornax4j server is starting for " + data().toAbsolutePath()), r.reason());
    }

    /** A server.json naming this very process, which proves itself: never signalled, as it would end the caller. */
    @Test void thisProcessIsNeverSignalled() throws Exception {
        long me = ProcessHandle.current().pid();
        ServerDiscoveryTest.ownerOnly(file(), ServerDiscoveryTest.file("http://127.0.0.1:" + port, port, me, ""));
        var h = new Host();
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertEquals(me, r.pid());
        assertTrue(r.reason().endsWith(" is this process; it stops as this app does"), r.reason());
        assertEquals(List.of(), h.asked);
    }

    /** The real Host's command runner: a command that hangs is ended at its timeout, one that can't start is 127. */
    @Test void aHungCommandIsEndedAtItsTimeout() {
        long t0 = System.nanoTime();
        Done d = ServiceManager.run(List.of("sleep", "30"), Duration.ofMillis(300));
        assertEquals(124, d.code(), d.out());
        assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(10), "not waited out");
        assertEquals(127, ServiceManager.run(List.of(tmp.resolve("no-such-command").toString()),
                Duration.ofSeconds(5)).code());
        assertEquals(new Done(0, "hi\n"), ServiceManager.run(List.of("sh", "-c", "echo hi"), Duration.ofSeconds(10)));
    }

    @Test void theUnitIsTheAccountsOwnFornaxUnit() {
        String unit = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
        assertEquals("fornax4j-0.4.service", ServiceManager.fornaxUnit(unit, 1000));
        assertNull(ServiceManager.fornaxUnit(unit, 1001), "another user's manager");
        assertEquals("fornax4j-dev-0123abcd.service", ServiceManager.fornaxUnit(
                "0::/user.slice/user@1000.service/app.slice/fornax4j-dev-0123abcd.service", 1000));
        assertNull(ServiceManager.fornaxUnit("0::/user.slice/user@1000.service/app.slice/app-org.gnome.Terminal.scope",
                1000));
        assertNull(ServiceManager.fornaxUnit("0::/system.slice/fornax4j-0.4.service", 1000), "a system unit");
        assertNull(ServiceManager.fornaxUnit("0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service/sub",
                1000), "a process below the unit's own cgroup isn't its main one");
        assertNull(ServiceManager.fornaxUnit("", 1000));
    }
}
