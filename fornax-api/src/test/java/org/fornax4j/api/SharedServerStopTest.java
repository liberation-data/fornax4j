package org.fornax4j.api;

import com.sun.net.httpserver.HttpServer;
import org.fornax4j.api.SharedServer.Environment;
import org.fornax4j.api.SharedServer.Options;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.api.SharedServer.StopResult.Outcome;
import org.fornax4j.api.internal.ServerLock;
import org.fornax4j.api.internal.ServiceManager;
import org.fornax4j.api.internal.ServiceManager.Done;
import org.fornax4j.api.internal.SocketOwner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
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
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link SharedServer#stop} with no real server, so no test can reach the user's own: a stand-in for the server's
 * process ({@link AttestingChild}, a JVM of its own that listens on loopback and attests for the file's token as the
 * real one does, whose pid the {@code server.json} names), a stand-in service manager ({@link Host}) that records what
 * it is asked and never runs systemctl or launchctl, and, but where a test shows the real check on Linux, a stand-in
 * socket-owner check ({@link Owner}). Each data directory is under tmp. fornax-cli's DetachTest stops a real
 * {@code fornax server --detach}.
 */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "the stand-ins are sleep and a JVM SIGTERM ends")
class SharedServerStopTest {
    @TempDir Path tmp;
    /** The processes started, each stopped after the test. */
    final List<Process> started = new ArrayList<>();
    /** The socket-owner check stop is given: a stand-in by default. */
    SocketOwner owner;
    final Owner standIn = new Owner();

    @BeforeEach void dirs() throws IOException {
        owner = standIn;
        Files.createDirectories(ServerDiscovery.hostDir(data()),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    @AfterEach void stopAll() throws InterruptedException {
        for (Process p : started) p.destroyForcibly().waitFor();
    }

    Path data() { return tmp.resolve("data"); }

    Path file() { return ServerDiscovery.file(data()); }

    /** A stand-in for the server: a JVM that listens, attesting for {@code token}, stopped by SIGTERM. */
    AttestingChild.Child serve(String token, String... more) throws IOException, InterruptedException {
        var c = AttestingChild.start(token, more);
        started.add(c.process());
        return c;
    }

    AttestingChild.Child serve() throws IOException, InterruptedException { return serve(ServerDiscoveryTest.TOKEN); }

    /** A process of this test's that isn't the server: a sleep. */
    Process sleep() throws IOException {
        Process p = new ProcessBuilder("sleep", "300").start();
        started.add(p);
        return p;
    }

    /** {@code c}'s {@code server.json}, naming its URL and pid, as a server writes it. */
    void listed(AttestingChild.Child c) throws IOException { listed(c.pid(), c.port()); }

    /** A {@code server.json} naming {@code pid} and the URL of {@code port}. */
    void listed(long pid, int port) throws IOException {
        ServerDiscoveryTest.ownerOnly(file(), ServerDiscoveryTest.file("http://127.0.0.1:" + port, port, pid, ""));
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
        return SharedServerStop.stop(Options.builder().dataDir(data()).timeout(timeout).build(), env, h, owner);
    }

    /** A stand-in service manager: what it is asked, in order, and what it answers. */
    static final class Host implements ServiceManager.Host {
        final List<List<String>> asked = new CopyOnWriteArrayList<>();
        final Set<Path> executables = new HashSet<>();
        final List<Long> cgroupsRead = new CopyOnWriteArrayList<>();
        String cgroup = "";
        Function<List<String>, Done> answers = c -> new Done(1, "");

        @Override public Done run(List<String> cmd) {
            asked.add(cmd);
            return answers.apply(cmd);
        }

        @Override public boolean isExecutable(Path p) { return executables.contains(p); }

        @Override public String cgroup(long pid) {
            cgroupsRead.add(pid);
            return cgroup;
        }

        @Override public int uid() { return 1000; }
    }

    /** A stand-in socket-owner check: what it is asked ({@code pid host:port}), and what it answers. */
    static final class Owner implements SocketOwner {
        final List<String> asked = new CopyOnWriteArrayList<>();
        Check answer = Check.OWNS;

        @Override public Check check(long pid, String host, int port) {
            asked.add(pid + " " + host + ":" + port);
            return answer;
        }
    }

    @Test void noServerIsNotRunning() {
        var h = new Host();
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.NOT_RUNNING, r.outcome(), r.reason());
        assertEquals(0, r.pid());
        assertEquals("no Fornax4j server is running for " + data().toAbsolutePath(), r.reason());
        assertTrue(r.gone());
        assertEquals(List.of(), h.asked);
        assertEquals(List.of(), standIn.asked);
    }

    /**
     * A server.json naming a live process that isn't the server (a crashed server's pid given to another process), whose
     * port answers for another token: it can't prove it, so it is left alone, running, its file in place.
     */
    @Test void aPidThatIsntTheServerIsLeftAlone() throws Exception {
        var other = serve(ServerDiscoveryTest.TOKEN.replace('k', 'q'));
        listed(other);
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
        h.executables.add(Path.of("/usr/bin/systemctl"));
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.NOT_RUNNING, r.outcome(), r.reason());
        assertEquals("no Fornax4j server is running for " + data().toAbsolutePath() + "; its server.json names pid "
                + other.pid() + ", which didn't prove it is the server, so it was left alone", r.reason());
        assertFalse(other.process().waitFor(1, TimeUnit.SECONDS), "never signalled");
        assertTrue(Files.exists(file()), "its file is left as it is");
        assertEquals(List.of(), h.asked, "nothing asked of the service manager");
        assertEquals(List.of(), standIn.asked);
    }

    /** The server's own process, shown by /proc to own the socket it answered on: sent SIGTERM, and gone. */
    @Test @EnabledOnOs(OS.LINUX)
    void aServerOfNoUnitIsSentSigterm() throws Exception {
        owner = SocketOwner.REAL;
        var c = serve();
        listed(c);
        withdrawnOnExit(c.process());
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/app-ghostty.scope\n";   // a terminal's, say
        h.executables.add(Path.of("/usr/bin/systemctl"));
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertEquals(c.pid(), r.pid());
        assertEquals("stopped the Fornax4j server at http://127.0.0.1:" + c.port() + " (pid " + c.pid()
                + ") by SIGTERM", r.reason());
        assertTrue(c.process().waitFor(5, TimeUnit.SECONDS));
        assertEquals(143, c.process().exitValue(), "SIGTERM: 128 + 15");
        assertEquals(List.of(), h.asked);
        assertFalse(Files.exists(file()));
    }

    /**
     * A server.json naming another live process of this account's (a sleep), while the server on its port proves
     * itself: a server in a Flatpak or Snap sandbox writes its pid in its own numbering, another process's outside it.
     * /proc shows the pid doesn't own the socket, so nothing is done to it: not signalled, its cgroup not even read to
     * choose a unit, and nothing asked of the service manager.
     */
    @Test @EnabledOnOs(OS.LINUX)
    void aPidThatDoesntOwnTheServersSocketIsntSignalled() throws Exception {
        owner = SocketOwner.REAL;
        var server = serve();
        Process other = sleep();
        listed(other.pid(), server.port());
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
        h.executables.add(Path.of("/usr/bin/systemctl"));
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertEquals(other.pid(), r.pid());
        assertEquals("the Fornax4j server at http://127.0.0.1:" + server.port() + " (pid " + other.pid() + ") answered "
                + "as the server, but pid " + other.pid() + " couldn't be shown to own the socket it answered on: pid "
                + other.pid() + " doesn't hold the socket listening on 127.0.0.1:" + server.port() + "; it wasn't "
                + "stopped, as nothing is signalled that isn't shown to be the server", r.reason());
        assertFalse(other.waitFor(1, TimeUnit.SECONDS), "the other process never signalled");
        assertTrue(other.isAlive());
        assertTrue(server.process().isAlive(), "nor the server");
        assertEquals(List.of(), h.asked, "nothing asked of the service manager");
        assertEquals(List.of(), h.cgroupsRead, "its cgroup not read to choose a unit");
    }

    /** Where the owner can't be shown (no /proc or lsof, another OS): couldn't, and no path acts on the pid. */
    @Test void anOwnerThatCantBeShownIsntSignalled() throws Exception {
        var c = serve();
        listed(c);
        standIn.answer = SocketOwner.Check.not("which process owns a socket can't be checked on Plan 9");
        for (String os : List.of("Linux", "Mac OS X", "FreeBSD")) {
            var h = new Host();
            h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
            h.executables.addAll(List.of(Path.of("/usr/bin/systemctl"), Path.of("/bin/launchctl")));
            h.answers = cmd -> new Done(0, "gui/1000/org.fornax4j.server-0.4 = {\n\tpid = " + c.pid() + "\n}\n");
            StopResult r = stop(os, h);
            assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), os + ": " + r.reason());
            assertTrue(r.reason().endsWith(" couldn't be shown to own the socket it answered on: which process owns a "
                    + "socket can't be checked on Plan 9; it wasn't stopped, as nothing is signalled that isn't shown "
                    + "to be the server"), r.reason());
            assertEquals(List.of(), h.asked, os + ": nothing asked of the service manager");
            assertEquals(List.of(), h.cgroupsRead, os);
        }
        assertEquals(List.of(c.pid() + " 127.0.0.1:" + c.port(), c.pid() + " 127.0.0.1:" + c.port(),
                c.pid() + " 127.0.0.1:" + c.port()), standIn.asked);
        assertFalse(c.process().waitFor(1, TimeUnit.SECONDS), "never signalled");
        assertTrue(Files.exists(file()));
    }

    @Test void aServerFileLeftBehindIsSaid() throws Exception {
        var c = serve();
        listed(c);
        StopResult r = stop("Linux", new Host());
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertTrue(r.reason().endsWith("by SIGTERM; it left its server.json behind, which apps pass over and the next "
                + "server replaces"), r.reason());
        assertEquals(List.of(c.pid() + " 127.0.0.1:" + c.port()), standIn.asked);
    }

    /** A server in a Fornax4j unit of the user's systemd: stopped through it, so the unit doesn't start it again. */
    @Test void aServerInTheUserUnitIsStoppedThroughSystemctl() throws Exception {
        var c = serve();
        Process p = c.process();
        listed(c);
        withdrawnOnExit(p);
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
        h.executables.add(Path.of("/usr/bin/systemctl"));
        h.answers = cmd -> {
            p.destroy();   // as the unit's stop does: its main process sent SIGTERM, and waited for
            return new Done(0, "");
        };
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertEquals(List.of(List.of("/usr/bin/systemctl", "--user", "stop", "--no-block", "fornax4j-0.4.service")),
                h.asked);
        assertEquals("stopped the Fornax4j server at http://127.0.0.1:" + c.port() + " (pid " + c.pid() + ") through "
                + "the user unit fornax4j-0.4.service (--user stop --no-block fornax4j-0.4.service)", r.reason());
        assertEquals(List.of(c.pid() + " 127.0.0.1:" + c.port()), standIn.asked, "its socket's owner shown first");
    }

    @Test void aTransientDetachUnitIsStoppedThroughSystemctlToo() throws Exception {
        var c = serve();
        listed(c);
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4-0123abcd.service\n";
        h.executables.add(Path.of("/bin/systemctl"));
        h.answers = cmd -> { c.process().destroy(); return new Done(0, ""); };
        assertEquals(Outcome.STOPPED, stop("Linux", h).outcome());
        assertEquals(List.of(List.of("/bin/systemctl", "--user", "stop", "--no-block",
                "fornax4j-0.4-0123abcd.service")), h.asked);
    }

    @Test void aUnitThatWontStopIsSaidAndNoSignalSent() throws Exception {
        var c = serve();
        listed(c);
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
        h.executables.add(Path.of("/usr/bin/systemctl"));
        h.answers = cmd -> new Done(1, "Failed to stop fornax4j-0.4.service: Access denied\n");
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertFalse(r.gone());
        assertEquals("/usr/bin/systemctl --user stop --no-block fornax4j-0.4.service exited with code 1: Failed to "
                + "stop fornax4j-0.4.service: Access denied; the Fornax4j server at http://127.0.0.1:" + c.port()
                + " (pid " + c.pid() + ") wasn't stopped", r.reason());
        assertFalse(c.process().waitFor(1, TimeUnit.SECONDS), "not signalled behind the unit's back");
    }

    @Test void aUnitWithNoSystemctlFallsBackToSigterm() throws Exception {
        var c = serve();
        listed(c);
        var h = new Host();
        h.cgroup = "0::/user.slice/user@1000.service/app.slice/fornax4j-0.4.service\n";
        StopResult r = stop("Linux", h);
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertTrue(r.reason().contains(" by SIGTERM"), r.reason());
        assertEquals(List.of(), h.asked);
    }

    /** On macOS, the launchd agent of the server's line whose pid it is: stopped through launchctl. */
    @Test void aServerOfTheLaunchAgentIsStoppedThroughLaunchctl() throws Exception {
        var c = serve();
        listed(c);
        var h = new Host();
        h.executables.add(Path.of("/bin/launchctl"));
        h.answers = cmd -> {
            if (cmd.get(1).equals("print"))
                return new Done(0, "gui/1000/org.fornax4j.server-0.4 = {\n\tstate = running\n\tpid = " + c.pid()
                        + "\n\tendpoints = {\n\t\tpid = 1\n\t}\n}\n");
            c.process().destroy();
            return new Done(0, "");
        };
        StopResult r = stop("Mac OS X", h);
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertEquals(List.of(List.of("/bin/launchctl", "print", "gui/1000/org.fornax4j.server-0.4"),
                List.of("/bin/launchctl", "kill", "SIGTERM", "gui/1000/org.fornax4j.server-0.4")), h.asked);
        assertTrue(r.reason().contains("through the launchd agent org.fornax4j.server-0.4"), r.reason());
        assertEquals(List.of(c.pid() + " 127.0.0.1:" + c.port()), standIn.asked);
    }

    /** An agent whose pid is another's (an old run's, or none): the server isn't the agent's, so it is sent SIGTERM. */
    @Test void aServerThatIsntTheAgentsIsSentSigterm() throws Exception {
        var c = serve();
        listed(c);
        var h = new Host();
        h.executables.add(Path.of("/bin/launchctl"));
        h.answers = cmd -> new Done(0, "gui/1000/org.fornax4j.server-0.4 = {\n\tstate = not running\n}\n");
        StopResult r = stop("Mac OS X", h);
        assertEquals(Outcome.STOPPED, r.outcome(), r.reason());
        assertTrue(r.reason().endsWith(" by SIGTERM; it left its server.json behind, which apps pass over and the next "
                + "server replaces"), r.reason());
        assertEquals(1, h.asked.size(), "print only");
    }

    @Test void windowsCantStopOneYet() throws Exception {
        var c = serve();
        listed(c);
        StopResult r = stop("Windows 11", new Host());
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome());
        assertEquals(c.pid(), r.pid());
        assertTrue(r.reason().startsWith("stopping the Fornax4j server at http://127.0.0.1:" + c.port() + " (pid "
                + c.pid() + ") isn't available on Windows yet"), r.reason());
        assertFalse(c.process().waitFor(1, TimeUnit.SECONDS));
    }

    /** One that doesn't end within the wait: said as not stopped, and nothing more forceful sent. */
    @Test void aServerStillRunningAtTheEndOfTheWaitIsSaid() throws Exception {
        var c = serve(ServerDiscoveryTest.TOKEN, "hold");
        listed(c);
        StopResult r = stop("Linux", new Host(), Duration.ofSeconds(1));
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertTrue(r.reason().endsWith(" was asked to stop by SIGTERM, but hadn't ended within "
                + SharedServerStop.MIN_WAIT.toSeconds() + " s: it may still be finishing a model's load or call, so "
                + "look again soon; nothing more forceful was sent"), r.reason());
        assertTrue(c.process().isAlive());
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
        var c = serve(ServerDiscoveryTest.TOKEN.replace('k', 'q'));   // no proof, as one too busy to answer gives none
        Process p = c.process();
        listed(c);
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
        HttpServer here = AttestingChild.serve(ServerDiscoveryTest.TOKEN);
        StopResult r;
        var h = new Host();
        try {
            listed(me, here.getAddress().getPort());
            r = stop("Linux", h);
        } finally {
            here.stop(0);
        }
        assertEquals(Outcome.COULD_NOT_STOP, r.outcome(), r.reason());
        assertEquals(me, r.pid());
        assertTrue(r.reason().endsWith(" is this process; it stops as this app does"), r.reason());
        assertEquals(List.of(), h.asked);
        assertEquals(List.of(), standIn.asked);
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
