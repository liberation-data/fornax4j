package org.fornax4j.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The route {@code fornax server --detach} takes out of its starter (#1193), chosen and taken on a fake machine
 * ({@link DetachRoute.Host}): which commands it asks, in which order, and what it starts. The systemd-run route on a
 * real systemd is {@link DetachSystemdTest}'s, and the launchd agent's on a real launchd {@link DetachLaunchdTest}'s.
 */
class DetachRouteTest {
    /** A machine with the files and commands a test gives it, recording each command it is asked to run. */
    static final class FakeHost implements DetachRoute.Host {
        final Map<String, String> env = new HashMap<>();
        final Set<Path> executables = new HashSet<>();
        final Set<Path> sockets = new HashSet<>();
        final Map<String, String> cgroups = new HashMap<>();
        /** The answer to each command, by its words joined with spaces; a command not given exits 1. */
        Function<String, DetachRoute.Done> answers = c -> new DetachRoute.Done(1, "");
        final List<String> ran = new ArrayList<>();
        /** Each variable, file and socket it was asked about, a variable's name with a {@code $} before it. */
        final List<String> probed = new ArrayList<>();

        @Override public String env(String name) {
            probed.add("$" + name);
            return env.get(name);
        }
        @Override public boolean isExecutable(Path p) {
            probed.add(p.toString());
            return executables.contains(p);
        }
        @Override public boolean isSocket(Path p) {
            probed.add(p.toString());
            return sockets.contains(p);
        }
        @Override public DetachRoute.Done run(List<String> cmd) {
            String c = String.join(" ", cmd);
            ran.add(c);
            return answers.apply(c);
        }
        /** What {@link #start} was given, and the process it gives back: one that has exited with code 1. */
        final List<ProcessBuilder> startedWith = new ArrayList<>();
        Process process = new Exited(1);

        @Override public Process start(ProcessBuilder pb) {
            startedWith.add(pb);
            return process;
        }
        @Override public String cgroup(long pid) { return cgroups.getOrDefault(Long.toString(pid), ""); }
        @Override public int uid() { return 501; }

        /** A Linux box with systemd {@code version} and a user manager running, but no fornax unit installed. */
        static FakeHost systemd(int version) {
            var h = new FakeHost();
            h.executables.addAll(List.of(Path.of("/usr/bin/systemd-run"), Path.of("/usr/bin/systemctl")));
            h.env.put("XDG_RUNTIME_DIR", "/run/user/1000");
            h.sockets.addAll(List.of(Path.of("/run/user/1000/systemd/private"), Path.of("/run/user/1000/bus")));
            h.answers = c -> c.equals("/usr/bin/systemd-run --version")
                    ? new DetachRoute.Done(0, "systemd " + version + " (" + version + ".2-1.fc45)\n+PAM +AUDIT\n")
                    : c.startsWith("/usr/bin/systemctl --user show -p LoadState --value")
                    ? new DetachRoute.Done(0, "not-found\n") : new DetachRoute.Done(1, "");
            return h;
        }
    }

    /** A process that has exited with {@code code}: a systemd-run that has ended. */
    static final class Exited extends Process {
        private final int code;

        Exited(int code) { this.code = code; }

        @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
        @Override public java.io.InputStream getInputStream() { return java.io.InputStream.nullInputStream(); }
        @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
        @Override public int waitFor() { return code; }
        @Override public int exitValue() { return code; }
        @Override public boolean isAlive() { return false; }
        @Override public void destroy() {}
    }

    /** A process still running: a systemd-run waiting for its server. */
    static class Running extends Process {
        @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
        @Override public java.io.InputStream getInputStream() { return java.io.InputStream.nullInputStream(); }
        @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
        @Override public int waitFor() { throw new UnsupportedOperationException(); }
        @Override public int exitValue() { throw new IllegalThreadStateException(); }
        @Override public boolean isAlive() { return true; }
        @Override public void destroy() {}
    }

    static final Path DATA = Path.of("/home/me/.local/share/fornax/server");

    DetachRoute.Route choose(String os, String line, boolean plain, String forced, FakeHost h) {
        return DetachRoute.choose(os, line, plain, forced, DATA, h);
    }

    @Test
    void onLinuxTheInstalledUserUnitComesFirst() {
        var h = FakeHost.systemd(262);
        var systemdRun = h.answers;
        h.answers = c -> c.equals("/usr/bin/systemctl --user show -p LoadState --value fornax4j-0.4.service")
                ? new DetachRoute.Done(0, "loaded\n") : systemdRun.apply(c);
        assertEquals(new DetachRoute.Route(DetachRoute.Kind.USER_UNIT, "fornax4j-0.4.service"),
                choose("Linux", "0.4", true, null, h));
        assertEquals(List.of("/usr/bin/systemctl --user show -p LoadState --value fornax4j-0.4.service"), h.ran,
                "found by the one property, before systemd-run is looked at");
    }

    @Test
    void optionsTheUnitCantTakeSkipItForSystemdRun() {
        var h = FakeHost.systemd(262);
        h.answers = c -> c.contains("LoadState") ? new DetachRoute.Done(0, "loaded\n")
                : new DetachRoute.Done(0, "systemd 262\n");
        var r = choose("Linux", "0.4", false, null, h);
        assertEquals(DetachRoute.Kind.SYSTEMD_RUN, r.kind());
        assertEquals(DetachRoute.transientUnit("0.4", DATA), r.name());
        assertTrue(h.ran.stream().noneMatch(c -> c.contains("LoadState")), "the unit isn't asked about: " + h.ran);
    }

    @Test
    void aUnitThatIsntLoadedIsntInstalled() {
        for (String state : List.of("not-found", "masked", "bad-setting", "")) {
            var h = FakeHost.systemd(262);
            var rest = h.answers;
            h.answers = c -> c.contains("LoadState") ? new DetachRoute.Done(0, state + "\n") : rest.apply(c);
            assertEquals(DetachRoute.Kind.SYSTEMD_RUN, choose("Linux", "0.4", true, null, h).kind(), state);
        }
        var h = FakeHost.systemd(262);   // no manager to ask
        var rest = h.answers;
        h.answers = c -> c.contains("LoadState") ? new DetachRoute.Done(1, "Failed to connect to bus\n")
                : rest.apply(c);
        assertEquals(DetachRoute.Kind.SYSTEMD_RUN, choose("Linux", "0.4", true, null, h).kind());
    }

    @Test
    void aBuildWithoutALineLooksForNoInstalledUnit() {
        var h = FakeHost.systemd(262);
        var r = choose("Linux", null, true, null, h);
        assertEquals(new DetachRoute.Route(DetachRoute.Kind.SYSTEMD_RUN, DetachRoute.transientUnit(null, DATA)), r);
        assertTrue(r.name().startsWith("fornax4j-dev-"), r.name());
        assertTrue(h.ran.stream().noneMatch(c -> c.contains("LoadState")), h.ran.toString());
    }

    @Test
    void withoutAUserManagerOrAnOldSystemdItIsASessionOfItsOwn() {
        var noRuntimeDir = FakeHost.systemd(262);
        noRuntimeDir.env.remove("XDG_RUNTIME_DIR");
        var noManager = FakeHost.systemd(262);
        noManager.sockets.remove(Path.of("/run/user/1000/systemd/private"));
        var noBus = FakeHost.systemd(262);
        noBus.sockets.remove(Path.of("/run/user/1000/bus"));
        var old = FakeHost.systemd(249);   // its --setenv=NAME takes no value from the environment
        var noSystemdRun = FakeHost.systemd(262);
        noSystemdRun.executables.remove(Path.of("/usr/bin/systemd-run"));
        for (var h : List.of(noRuntimeDir, noManager, noBus, old, noSystemdRun))
            assertEquals(new DetachRoute.Route(DetachRoute.Kind.SESSION, null), choose("Linux", "0.4", true, null, h));
        // a bus named by the variable, its socket elsewhere, will do
        noBus.env.put("DBUS_SESSION_BUS_ADDRESS", "unix:path=/elsewhere/bus");
        assertEquals(DetachRoute.Kind.SYSTEMD_RUN, choose("Linux", "0.4", true, null, noBus).kind());
        assertEquals(DetachRoute.Kind.SYSTEMD_RUN, choose("Linux", "0.4", true, null, FakeHost.systemd(250)).kind());
    }

    @Test
    void theRoutePropertyForcesASession() {
        var h = FakeHost.systemd(262);
        assertEquals(DetachRoute.Kind.SESSION, choose("Linux", "0.4", true, "session", h).kind());
        assertEquals(List.of(), h.ran, "nothing asked");
        assertEquals(DetachRoute.Kind.SYSTEMD_RUN, choose("Linux", "0.4", true, "auto", h).kind());
    }

    @Test
    void onMacTheInstalledAgentElseASession() {
        var h = new FakeHost();
        h.executables.add(Path.of("/bin/launchctl"));
        h.answers = c -> new DetachRoute.Done(
                c.equals("/bin/launchctl print gui/501/org.fornax4j.server-0.4") ? 0 : 113, "");
        assertEquals(new DetachRoute.Route(DetachRoute.Kind.LAUNCHD_AGENT, "org.fornax4j.server-0.4"),
                choose("Mac OS X", "0.4", true, null, h));
        assertEquals(DetachRoute.Kind.SESSION, choose("Mac OS X", "0.5", true, null, h).kind(), "none for 0.5");
        h.ran.clear();
        assertEquals(DetachRoute.Kind.SESSION, choose("Mac OS X", "0.4", false, null, h).kind(), "options given");
        assertEquals(List.of(), h.ran);
        // no systemd-run on a Mac, even one that has the files
        assertEquals(DetachRoute.Kind.SESSION, choose("Mac OS X", null, true, null, FakeHost.systemd(262)).kind());
    }

    @Test
    void eachOsAsksOnlyForItsOwnServiceManager() {
        // a Mac is never asked for systemd's files, variables or commands, nor Linux for launchctl, even where both
        // are there (a test double, a toolbox, a port)
        var mac = FakeHost.systemd(262);
        mac.executables.add(Path.of("/bin/launchctl"));
        assertEquals(DetachRoute.Kind.SESSION, choose("Mac OS X", "0.4", true, null, mac).kind());
        assertEquals(List.of("/bin/launchctl"), mac.probed);
        assertEquals(List.of("/bin/launchctl print gui/501/org.fornax4j.server-0.4"), mac.ran);

        var linux = FakeHost.systemd(262);
        linux.executables.add(Path.of("/bin/launchctl"));
        assertEquals(DetachRoute.Kind.SYSTEMD_RUN, choose("Linux", "0.4", true, null, linux).kind());
        assertTrue(linux.probed.stream().noneMatch(p -> p.contains("launchctl")), linux.probed.toString());
        assertTrue(linux.ran.stream().noneMatch(c -> c.contains("launchctl")), linux.ran.toString());

        // nor any other system for either, which a session serves
        var other = FakeHost.systemd(262);
        other.executables.add(Path.of("/bin/launchctl"));
        assertEquals(DetachRoute.Kind.SESSION, choose("FreeBSD", "0.4", true, null, other).kind());
        assertEquals(List.of(), other.probed);
        assertEquals(List.of(), other.ran);
    }

    @Test
    void aLinuxWithoutSystemdIsASessionAskingNoCommand() {
        // Alpine's OpenRC, a container, WSL without systemd: no systemctl or systemd-run, so nothing is run, and
        // nothing can say a word on stderr
        var h = new FakeHost();
        h.env.put("XDG_RUNTIME_DIR", "/run/user/1000");
        assertEquals(new DetachRoute.Route(DetachRoute.Kind.SESSION, null), choose("Linux", "0.4", true, null, h));
        assertEquals(List.of(), h.ran);
    }

    @Test
    void plainIsNoOptionButTheWaitTheDefaultDataDirectoryAndNoKeyInTheEnvironment() {
        Path def = Path.of("/home/me/.local/share/fornax/server");
        Function<List<String>, Args> args = l -> Args.parse(l, Server.OPTIONS, Server.FLAGS, Server.SHORT);
        Map<String, String> none = Map.of();
        assertTrue(DetachRoute.plain(args.apply(List.of("--detach")), def, def, none::get));
        assertTrue(DetachRoute.plain(args.apply(List.of("--detach", "--wait", "30", "--data-dir", def + "/")), def,
                def, none::get));
        // what SharedServer runs the launcher with, its data directory always passed (#1261): still plain for the
        // shared one, so an installed unit or agent serves it; another one isn't
        assertTrue(DetachRoute.plain(args.apply(List.of("--detach", "--wait", "9", "--data-dir", def.toString())), def,
                def, none::get));
        assertFalse(DetachRoute.plain(args.apply(List.of("--detach", "--wait", "9", "--data-dir", "/srv/mine")),
                Path.of("/srv/mine"), def, none::get));
        assertFalse(DetachRoute.plain(args.apply(List.of("--detach", "--port", "0")), def, def, none::get));
        assertFalse(DetachRoute.plain(args.apply(List.of("--detach", "-m", "qwen3-4b")), def, def, none::get));
        assertFalse(DetachRoute.plain(args.apply(List.of("--detach", "--warm-up")), def, def, none::get));
        assertFalse(DetachRoute.plain(args.apply(List.of("--detach", "--api-key", "k")), def, def, none::get));
        assertFalse(DetachRoute.plain(args.apply(List.of("--detach")), Path.of("/elsewhere"), def, none::get));
        assertFalse(DetachRoute.plain(args.apply(List.of("--detach")), def, def,
                Map.of("FORNAX_API_KEY", "sk-1")::get));
        assertFalse(DetachRoute.plain(args.apply(List.of("--detach")), def, def, Map.of(Keys.ENV, "/k")::get));
        assertTrue(DetachRoute.plain(args.apply(List.of("--detach")), def, def, Map.of("FORNAX_API_KEY", " ")::get));
    }

    @Test
    void theTransientUnitIsNamedByTheLineAndTheDataDirectory() {
        String a = DetachRoute.transientUnit("0.4", Path.of("/d/one"));
        assertTrue(a.matches("fornax4j-0\\.4-[0-9a-f]{8}\\.service"), a);
        assertEquals(a, DetachRoute.transientUnit("0.4", Path.of("/d/x/../one")), "one name for one directory");
        assertNotEquals(a, DetachRoute.transientUnit("0.4", Path.of("/d/two")));
        assertNotEquals(DetachRoute.userUnit("0.4"), a);
        assertEquals("fornax4j-0.4.service", DetachRoute.userUnit("0.4"));
        assertEquals("org.fornax4j.server-0.4", DetachRoute.agentLabel("0.4"));
    }

    @Test
    void systemdRunGetsTheEnvironmentByNameAloneAndTheLogAppended() {
        Map<String, String> env = new HashMap<>(Map.of("FORNAX_API_KEY", "sk-secret-1193", "FORNAX_DATA_DIR", "/d",
                "JAVA_OPTS", "-Xmx2g", "HF_HUB_OFFLINE", "1", "INVOCATION_ID", "abc", "LISTEN_FDS", "3",
                "BASH_FUNC_x%%", "() { :; }", "ODD", "a\u0001b", "TABBED", "a\tb"));
        List<String> names = DetachRoute.passedOn(env);
        assertEquals(List.of("FORNAX_API_KEY", "FORNAX_DATA_DIR", "HF_HUB_OFFLINE", "JAVA_OPTS", "TABBED"), names);
        Path log = Path.of("/d/hosts/box/server.log");
        List<String> cmd = DetachRoute.systemdRun(Path.of("/usr/bin/systemd-run"), "fornax4j-0.4-0123abcd.service",
                log, Path.of("/d"), names, List.of(), List.of("/opt/fornax/bin/fornax", "server", "--port=0",
                        "--model=a$b"));
        assertEquals(List.of("/usr/bin/systemd-run", "--user", "--wait", "--collect", "--quiet", "--same-dir",
                "--unit=fornax4j-0.4-0123abcd.service"), cmd.subList(0, 7));
        assertTrue(cmd.containsAll(List.of("Type=exec", "SuccessExitStatus=143", "KillMode=mixed",
                "StandardOutput=append:" + log, "StandardError=inherit")), cmd.toString());
        assertTrue(cmd.contains("--setenv=FORNAX_API_KEY"), cmd.toString());
        assertTrue(cmd.stream().noneMatch(s -> s.contains("sk-secret-1193")), "no value on the command line: " + cmd);
        assertTrue(cmd.stream().noneMatch(s -> s.contains("INVOCATION_ID")), cmd.toString());
        // the server's command after --, a $ doubled so systemd's expansion gives it back as it was
        int dashes = cmd.indexOf("--");
        assertEquals(List.of("/opt/fornax/bin/fornax", "server", "--port=0", "--model=a$$b"),
                cmd.subList(dashes + 1, cmd.size()));
    }

    /**
     * The transient unit of a server started without a launcher (#1404) runs it with the natives on its command line,
     * as {@link Detach#serverCommand} gives them, a path with spaces kept whole, and never with
     * {@code FORNAX_LIBRARY_PATH} in its environment: the shared server's environment drops it, so the unit isn't
     * given it by name either.
     */
    @Test
    void aTransientUnitWithoutALauncherCarriesTheNativesOnItsCommandLine() {
        String natives = "/opt/Fornax Studio/resources/server/native";
        Args a = Args.parse(List.of("--detach"), Server.OPTIONS, Server.FLAGS, Server.SHORT);
        List<String> server = Detach.serverCommand(a, null, Path.of("/opt/Fornax Studio/resources/server/jre/bin/java"),
                List.of("--enable-native-access=ALL-UNNAMED", Main.class.getName(), "server", "--detach"),
                "/opt/Fornax Studio/resources/server/fornax-cli/lib/fornax-cli-0.4.9.jar", List.of(natives));
        var shared = new org.fornax4j.api.SharedLocations(Path.of("/home/jb/.local/share/fornax/server"), "the default",
                Path.of("/home/jb/.cache/huggingface"), "the default", List.of(), "the default");
        Map<String, String> env = new HashMap<>(Map.of("FORNAX_LIBRARY_PATH", natives, "PATH", "/usr/bin"));
        Detach.environment(env, null, shared.dataDir(), null, shared);
        List<String> names = DetachRoute.passedOn(env);
        assertFalse(names.contains("FORNAX_LIBRARY_PATH"), names.toString());
        List<String> cmd = DetachRoute.systemdRun(Path.of("/usr/bin/systemd-run"), "fornax4j-0.4-0123abcd.service",
                Path.of("/d/hosts/box/server.log"), shared.dataDir(), names, List.of(), server);
        List<String> line = cmd.subList(cmd.indexOf("--") + 1, cmd.size());
        assertEquals(server, line);
        assertTrue(line.contains("-Dfornax.library.path=" + natives), line.toString());
        assertTrue(cmd.stream().noneMatch(s -> s.startsWith("--setenv=FORNAX_LIBRARY_PATH")), cmd.toString());
    }

    @Test
    void aLineGivenAsAVersionIsReadAsTheBuildsWouldBe() {
        assertEquals("0.0", DetachRoute.line("0.0"));
        assertEquals("0.4", DetachRoute.line("0.4.7"));
        assertNull(DetachRoute.line("dev"), "unread: no line, so no installed unit is looked for");
        assertEquals(DetachRoute.line(), DetachRoute.line(null), "unset: the build's own");
    }

    @Test
    void theInstalledServicesAreStartedByName() {
        assertEquals(List.of("/usr/bin/systemctl", "--user", "start", "fornax4j-0.4.service"),
                DetachRoute.unitStart(Path.of("/usr/bin/systemctl"), "fornax4j-0.4.service"));
        assertEquals(List.of("/bin/launchctl", "kickstart", "gui/501/org.fornax4j.server-0.4"),
                DetachRoute.kickstart(501, "org.fornax4j.server-0.4"));
    }

    @Test
    void theirOutputIsRead() {
        assertEquals(262, DetachRoute.systemdVersion("systemd 262 (262.2-1.fc45)\n+PAM"));
        assertEquals(0, DetachRoute.systemdVersion("something else"));
        assertEquals(Map.of("ActiveState", "failed", "ExecMainStatus", "1"),
                DetachRoute.properties("ActiveState=failed\nExecMainStatus=1\nnoise\n"));
        String print = """
                gui/501/org.fornax4j.server-0.4 = {
                \tactive count = 1
                \tpath = /Users/me/Library/LaunchAgents/org.fornax4j.server-0.4.plist
                \tstate = running
                \tprogram = /usr/local/bin/fornax
                \tenvironment = {
                \t\tstate = nested
                \t}
                \truns = 2
                \tpid = 4242
                \tlast exit code = 3
                }
                """;
        var p = DetachRoute.launchdProperties(print);
        assertEquals("running", p.get("state"));
        assertEquals("4242", p.get("pid"));
        assertEquals("3", p.get("last exit code"));
        assertEquals(2, DetachRoute.runs(p));
        assertTrue(DetachRoute.inUnit("0::/user.slice/user-1000.slice/user@1000.service/app.slice/"
                + "fornax4j-0.4-0123abcd.service\n", "fornax4j-0.4-0123abcd.service"));
        assertFalse(DetachRoute.inUnit("0::/user.slice/user-1000.slice/user@1000.service/app.slice/"
                + "app-gnome-x.scope\n", "fornax4j-0.4-0123abcd.service"));
    }

    @Test
    void aUnitThatStopsBeforeServingGivesItsCode() {
        var h = FakeHost.systemd(262);
        String[] state = {"LoadState=loaded\nActiveState=active\nSubState=running\nExecMainStatus=0\n"};
        h.answers = c -> c.contains("show -p LoadState,ActiveState") ? new DetachRoute.Done(0, state[0])
                : c.contains("journalctl") ? new DetachRoute.Done(0, "fornax: no such keys file\n")
                : new DetachRoute.Done(1, "");
        h.executables.add(Path.of("/usr/bin/journalctl"));
        var s = new DetachRoute.UserUnitStart("fornax4j-0.4.service", h);
        assertEquals(OptionalInt.empty(), s.exited());
        state[0] = "LoadState=loaded\nActiveState=activating\nSubState=auto-restart\nExecMainStatus=1\n";
        assertEquals(OptionalInt.of(1), s.exited(), "about to restart: failed once, it fails again");
        state[0] = "LoadState=loaded\nActiveState=failed\nSubState=failed\nExecMainStatus=3\n";
        assertEquals(OptionalInt.of(3), s.exited());
        state[0] = "LoadState=not-found\nActiveState=inactive\nSubState=dead\nExecMainStatus=0\n";
        assertEquals(OptionalInt.of(-1), s.exited(), "unloaded: stopped, its code unknown");
        assertEquals("fornax: no such keys file", s.tail());
        assertEquals("systemctl --user stop fornax4j-0.4.service", s.stop(0));
        h.cgroups.put("77", "0::/user.slice/user-1000.slice/user@1000.service/app.slice/fornax4j-0.4.service\n");
        assertTrue(s.isServer(77));
        assertFalse(s.isServer(78));
    }

    @Test
    void theWaitFailsAUnitThatExitsWithItsCodeAndJournal() throws IOException {
        var h = FakeHost.systemd(262);
        h.executables.add(Path.of("/usr/bin/journalctl"));
        h.answers = c -> c.equals("/usr/bin/systemctl --user start fornax4j-0.4.service") ? new DetachRoute.Done(0, "")
                : c.contains("show -p LoadState,ActiveState")
                ? new DetachRoute.Done(0, "LoadState=loaded\nActiveState=failed\nSubState=failed\nExecMainStatus=1\n")
                : c.contains("journalctl") ? new DetachRoute.Done(0, "the server's reason\n")
                : new DetachRoute.Done(1, "");
        var r = new DetachRoute.Route(DetachRoute.Kind.USER_UNIT, "fornax4j-0.4.service");
        var started = DetachRoute.start(r, List.of(), Map.of(), Path.of("/nonexistent-data"), null, 0, h);
        var err = new ByteArrayOutputStream();
        var e = assertThrows(Main.Failure.class, () -> Detach.await(started, Path.of("/nonexistent-data"),
                java.time.Duration.ofSeconds(5), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8)));
        assertEquals(1, e.code);
        assertTrue(e.getMessage().contains("the detached server (the user unit fornax4j-0.4.service) exited with "
                + "code 1 before serving; the end of its log, the unit's, journalctl --user -u fornax4j-0.4.service:\n"
                + "the server's reason"), e.getMessage());
        // a unit that won't start says systemctl's words
        h.answers = c -> new DetachRoute.Done(5, "Unit fornax4j-0.4.service has a bad setting.");
        var f = assertThrows(Main.Failure.class, () -> DetachRoute.start(r, List.of(), Map.of(), Path.of("/d"), null,
                0, h));
        assertTrue(f.getMessage().contains("couldn't start the user unit fornax4j-0.4.service (systemctl exited with "
                + "code 5): Unit fornax4j-0.4.service has a bad setting."), f.getMessage());
    }

    @Test
    void aLaunchdRunCountsOnlyOnceItIsThisKickstartsRun() {
        var h = new FakeHost();
        String[] print = {"x = {\n\tstate = not running\n\truns = 4\n\tlast exit code = 1\n}\n"};
        h.answers = c -> c.startsWith("/bin/launchctl print") ? new DetachRoute.Done(0, print[0])
                : new DetachRoute.Done(0, "");
        var s = new DetachRoute.AgentStart("org.fornax4j.server-0.4", 4, null, 0, h);
        assertEquals(OptionalInt.empty(), s.exited(), "the run before the kickstart's code isn't this one's");
        print[0] = "x = {\n\tstate = running\n\truns = 5\n\tpid = 99\n\tlast exit code = 1\n}\n";
        assertEquals(OptionalInt.empty(), s.exited());
        assertTrue(s.isServer(99));
        assertFalse(s.isServer(98));
        print[0] = "x = {\n\tstate = not running\n\truns = 5\n\tlast exit code = 3\n}\n";
        assertEquals(OptionalInt.of(3), s.exited());
    }

    @Test
    void systemdRunUnsetsTheManagersVariablesThisCommandHasnt() throws IOException {
        // the user's manager hands a unit its own environment, a desktop session's imported: what this command
        // doesn't have, or has dropped (JAVA_TOOL_OPTIONS), mustn't reach the server from there
        var h = FakeHost.systemd(262);
        var rest = h.answers;
        h.answers = c -> c.equals("/usr/bin/systemctl --user show-environment") ? new DetachRoute.Done(0, """
                HOME=/home/me
                EDITOR=vi
                JAVA_TOOL_OPTIONS=-agentlib:jdwp=transport=dt_socket
                FORNAX_API_KEY=sk-from-the-manager
                MULTI=$'a\\nb'
                INVOCATION_ID=abc
                """) : rest.apply(c);
        var r = new DetachRoute.Route(DetachRoute.Kind.SYSTEMD_RUN, "fornax4j-0.4-0123abcd.service");
        Map<String, String> env = Map.of("HOME", "/home/me", "PATH", "/usr/bin", "EDITOR", "nano");
        DetachRoute.start(r, List.of("/opt/fornax/bin/fornax", "server"), env, Path.of("/d"),
                Path.of("/d/server.log"), 0, h);
        var pb = h.startedWith.getFirst();
        List<String> cmd = pb.command();
        int unset = cmd.indexOf("UnsetEnvironment=FORNAX_API_KEY JAVA_TOOL_OPTIONS MULTI");
        assertTrue(unset > 0 && cmd.get(unset - 1).equals("-p") && unset < cmd.indexOf("--"), cmd.toString());
        assertTrue(cmd.containsAll(List.of("--setenv=EDITOR", "--setenv=HOME", "--setenv=PATH")), cmd.toString());
        assertTrue(cmd.stream().noneMatch(s -> s.contains("nano")), "no value on the command line: " + cmd);
        assertEquals(env, pb.environment(), "systemd-run's own environment, its --setenv=NAME's values");

        // a manager that can't be asked, or has nothing more: nothing unset
        for (var answer : List.of(new DetachRoute.Done(1, "Failed to connect to bus"),
                new DetachRoute.Done(0, "HOME=/home/me\nPATH=/bin\n"))) {
            h.answers = c -> c.endsWith("show-environment") ? answer : rest.apply(c);
            h.startedWith.clear();
            DetachRoute.start(r, List.of("/opt/fornax/bin/fornax", "server"), env, Path.of("/d"),
                    Path.of("/d/server.log"), 0, h);
            assertTrue(h.startedWith.getFirst().command().stream().noneMatch(a -> a.startsWith("UnsetEnvironment")),
                    answer.toString());
        }
    }

    /**
     * Through systemd-run the shared server's HOME is the account's, as through a session of its own (#1276): the
     * child's environment ({@link Detach#environment}) has it, and --setenv=HOME takes it from there, never this
     * command's HOME.
     */
    @Test
    @EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "the account's HOME is given on Linux and macOS")
    void throughSystemdRunTheSharedServersHomeIsTheAccounts() throws IOException {
        var shared = new org.fornax4j.api.SharedLocations(Path.of("/home/jb/.local/share/fornax/server"), "the default",
                Path.of("/home/jb/.cache/huggingface"), "the default", List.of(), "the default");
        var env = new HashMap<>(Map.of("HOME", "/some/other", "PATH", "/usr/bin"));
        Detach.environment(env, null, shared.dataDir(), null, shared);
        String account = org.fornax4j.api.internal.AccountHome.home();
        assertEquals(account, env.get("HOME"));
        var h = FakeHost.systemd(262);
        var r = new DetachRoute.Route(DetachRoute.Kind.SYSTEMD_RUN, "fornax4j-0.4-0123abcd.service");
        DetachRoute.start(r, List.of("/opt/fornax/bin/fornax", "server"), env, shared.dataDir(),
                shared.dataDir().resolve("server.log"), 0, h);
        var pb = h.startedWith.getFirst();
        assertTrue(pb.command().contains("--setenv=HOME"), pb.command().toString());
        assertEquals(account, pb.environment().get("HOME"), "the value its --setenv=HOME takes");
    }

    @Test
    void aSystemdRunRefusedForATakenNameJoinsTheUnitThatHasIt() {
        var h = FakeHost.systemd(262);
        String[] active = {"active"};
        h.answers = c -> c.contains("show -p ActiveState --value") ? new DetachRoute.Done(0, active[0] + "\n")
                : c.contains("show -p LoadState,ActiveState")
                ? new DetachRoute.Done(0, "LoadState=loaded\nActiveState=failed\nSubState=failed\nExecMainStatus=2\n")
                : new DetachRoute.Done(1, "");
        String unit = "fornax4j-0.4-0123abcd.service";
        var waiting = new DetachRoute.SystemdRunStart(new Running(), unit, Path.of("/d/server.log"), 0, h);
        assertFalse(waiting.joined(), "its systemd-run waits for the server it started");
        var s = new DetachRoute.SystemdRunStart(new Exited(1), unit, Path.of("/d/server.log"), 0, h);
        assertTrue(s.joined(), "its systemd-run has ended, so a server in the unit isn't the one it started");
        assertEquals(OptionalInt.empty(), s.exited(), "the unit by its name runs: another start's");
        assertTrue(s.joined());
        assertEquals(OptionalInt.of(2), s.exited(), "then the joined unit's end is the one waited for");
        active[0] = "inactive";   // nothing by its name: its own start failed
        var t = new DetachRoute.SystemdRunStart(new Exited(1), unit, Path.of("/d/server.log"), 0, h);
        assertEquals(OptionalInt.of(1), t.exited());
    }

    @Test
    void aTransientUnitStillStartingAfterTheWaitIsLeftRunningAndSaysHowToStopIt() {
        boolean[] released = {false};
        var systemdRun = new Running() {
            @Override public void destroy() { released[0] = true; }
        };
        String unit = "fornax4j-0.4-0123abcd.service";
        var s = new DetachRoute.SystemdRunStart(systemdRun, unit, Path.of("/d/server.log"), 0, FakeHost.systemd(262));
        var e = assertThrows(Main.Failure.class, () -> Detach.await(s, Path.of("/nonexistent-data"),
                java.time.Duration.ofSeconds(1), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(new ByteArrayOutputStream())));
        assertEquals(Detach.STILL_STARTING, e.code);
        assertEquals("the detached server (" + unit + ") is still starting after 1 s, and goes on: its log is "
                + "/d/server.log; systemctl --user stop " + unit + " stops it", e.getMessage());
        assertTrue(released[0], "its systemd-run let go of, which leaves the unit running");
    }

    @Test
    void aLaunchdExitCodeWithItsMeaningIsReadAndWordsItCantReadArentAnExit() {
        var h = new FakeHost();
        String[] print = {"x = {\n\tstate = not running\n\truns = 5\n\tlast exit code = 78: EX_CONFIG\n}\n"};
        h.answers = c -> new DetachRoute.Done(0, print[0]);
        var s = new DetachRoute.AgentStart("org.fornax4j.server-0.4", 4, null, 0, h);
        assertEquals(OptionalInt.of(78), s.exited());
        print[0] = "words launchctl never said before\n";
        assertEquals(OptionalInt.empty(), s.exited(), "loaded, as print exited 0: not gone");
        h.answers = c -> new DetachRoute.Done(113, "Could not find service");
        assertEquals(OptionalInt.of(-1), s.exited(), "unloaded meanwhile");
    }

    /**
     * {@code launchctl print} of a test agent on macOS 27.2 (#1197), as it said it with the user's name, uid and
     * session's numbers put back as placeholders: loaded but never run, then running, then ended by a signal, then by
     * an exit code. The agent's {@code DetachLaunchdTest} runs the route against the real one.
     */
    static final String NEVER_RUN = """
            gui/501/org.fornax4j.server-0.0 = {
            \tactive count = 0
            \tpath = /Users/me/tmp/org.fornax4j.server-0.0.plist
            \ttype = LaunchAgent
            \tstate = not running

            \tprogram = /usr/local/bin/fornax
            \targuments = {
            \t\t/usr/local/bin/fornax
            \t\tserver
            \t}

            \tstdout path = /Users/me/tmp/agent.out
            \tstderr path = /Users/me/tmp/agent.err
            \tinherited environment = {
            \t\tSSH_AUTH_SOCK => /var/run/com.apple.launchd.XXXXXXXXXX/Listeners
            \t}

            \tdefault environment = {
            \t\tPATH => /usr/bin:/bin:/usr/sbin:/sbin
            \t}

            \tenvironment = {
            \t\tOSLogRateLimit => 64
            \t\tXPC_SERVICE_NAME => org.fornax4j.server-0.0
            \t}

            \tdomain = gui/501 [100003]
            \tasid = 100003
            \tminimum runtime = 10
            \texit timeout = 5
            \truns = 0
            \tlast exit code = (never exited)

            \tspawn type = daemon (3)
            \tjetsam priority = 40
            \tjetsam memory limit (active) = (unlimited)
            \tjetsam memory limit (inactive) = (unlimited)
            \tjetsamproperties category = daemon
            \tjetsam thread limit = 32
            \tcpumon = default
            \tsanitizer flags = 0x0

            \tproperties = inferred program
            }
            """;

    /** The same agent running, after a run that exited with 3: {@code last exit code} is still that run's. */
    static final String RUNNING = """
            gui/501/org.fornax4j.server-0.0 = {
            \tactive count = 1
            \tpath = /Users/me/tmp/org.fornax4j.server-0.0.plist
            \ttype = LaunchAgent
            \tstate = running

            \tprogram = /usr/local/bin/fornax
            \tstdout path = /Users/me/tmp/agent.out
            \tstderr path = /Users/me/tmp/agent.err
            \tdomain = gui/501 [100003]
            \tasid = 100003
            \tminimum runtime = 10
            \texit timeout = 5
            \truns = 2
            \tpid = 4242
            \timmediate reason = non-ipc demand
            \tforks = 0
            \texecs = 1
            \tinitialized = 1
            \ttrampolined = 1
            \tstarted suspended = 0
            \tproxy started suspended = 0
            \tchecked allocations = 0 (queried = 1)
            \tchecked allocations reason = no host
            \tchecked allocations flags = 0x0
            \tlast exit code = 3

            \tresource coalition = {
            \t\tID = 256380
            \t\ttype = resource
            \t\tstate = active
            \t\tactive count = 1
            \t\tname = org.fornax4j.server-0.0
            \t}

            \tjetsam coalition = {
            \t\tID = 256381
            \t\ttype = jetsam
            \t\tstate = active
            \t\tactive count = 1
            \t\tname = org.fornax4j.server-0.0
            \t}

            \tspawn type = daemon (3)
            \tproperties = inferred program
            }
            """;

    /** {@link #RUNNING}'s run ended by a signal: launchd gives the signal in place of an exit code. */
    static final String KILLED = RUNNING.replace("\tstate = running", "\tstate = not running")
            .replace("\tpid = 4242\n", "").replace("\tlast exit code = 3", "\tlast terminating signal = Killed: 9");

    @Test
    void realLaunchctlPrintOutputIsReadAsTheRouteAssumes() {
        var p = DetachRoute.launchdProperties(NEVER_RUN);
        assertEquals("not running", p.get("state"));
        assertEquals(0, DetachRoute.runs(p));
        assertNull(p.get("pid"));
        assertEquals(OptionalInt.empty(), DetachRoute.lastExit(p), "(never exited)");
        assertEquals(Path.of("/Users/me/tmp/agent.err"), DetachRoute.agentLog(p), "stderr, where the server speaks");
        var running = DetachRoute.launchdProperties(RUNNING);
        assertEquals("running", running.get("state"), "the top level's, not a coalition's state = active");
        assertEquals("4242", running.get("pid"));
        assertEquals(2, DetachRoute.runs(running));
        var killed = DetachRoute.launchdProperties(KILLED);
        assertEquals(OptionalInt.of(137), DetachRoute.lastExit(killed), "128 + 9, as a shell says it");
        assertEquals(OptionalInt.of(143), DetachRoute.lastExit(Map.of("last terminating signal", "Terminated: 15")));
        assertEquals(OptionalInt.of(78), DetachRoute.lastExit(Map.of("last exit code", "78: EX_CONFIG")));
        assertEquals(Path.of("/Users/me/tmp/agent.out"), DetachRoute.agentLog(Map.of("stdout path",
                "/Users/me/tmp/agent.out")), "no stderr path: stdout's");
        assertNull(DetachRoute.agentLog(Map.of("stderr path", "relative")));
        assertNull(DetachRoute.agentLog(null));

        // the wait, through them: running is not an exit, though last exit code is 3; then the signal ends it at once
        var h = new FakeHost();
        String[] print = {RUNNING};
        h.answers = c -> new DetachRoute.Done(0, print[0]);
        var s = new DetachRoute.AgentStart("org.fornax4j.server-0.0", 1, null, 0, h);
        assertEquals(OptionalInt.empty(), s.exited());
        assertTrue(s.isServer(4242));
        print[0] = KILLED;
        assertEquals(OptionalInt.of(137), s.exited());
    }

    @Test
    void anAgentsFailureShowsThisStartsLinesOfItsLog(@org.junit.jupiter.api.io.TempDir Path tmp) throws IOException {
        Path log = java.nio.file.Files.writeString(tmp.resolve("agent.err"), "an earlier run's line\n");
        String print = NEVER_RUN.replace("/Users/me/tmp/agent.err", log.toString());
        String[] now = {print};
        var h = new FakeHost();
        h.answers = c -> c.contains(" kickstart ") ? new DetachRoute.Done(0, "") : new DetachRoute.Done(0, now[0]);
        var r = new DetachRoute.Route(DetachRoute.Kind.LAUNCHD_AGENT, "org.fornax4j.server-0.0");
        var started = DetachRoute.start(r, List.of(), Map.of(), Path.of("/nonexistent-data"), null, 0, h);
        java.nio.file.Files.writeString(log, "fornax: the server's reason\n", java.nio.file.StandardOpenOption.APPEND);
        now[0] = print.replace("\truns = 0", "\truns = 1").replace("(never exited)", "1");
        var e = assertThrows(Main.Failure.class, () -> Detach.await(started, Path.of("/nonexistent-data"),
                java.time.Duration.ofSeconds(5), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(new ByteArrayOutputStream())));
        assertEquals(1, e.code);
        assertEquals("the detached server (the launchd agent org.fornax4j.server-0.0) exited with code 1 before "
                + "serving; the end of its log, " + log + ":\nfornax: the server's reason", e.getMessage());
        // an agent that keeps no log says so
        var none = new DetachRoute.AgentStart("org.fornax4j.server-0.0", 0, null, 0, h);
        assertEquals("it keeps no log, as the agent sets no StandardErrorPath or StandardOutPath", none.log());
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void anAgentLogThatIsntAFileIsntOpened(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
        // a FIFO, say: opening it to read would wait for a writer, which the ended run no longer is
        Path fifo = tmp.resolve("agent.err");
        int made;
        try { made = new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor(); }
        catch (IOException e) { made = -1; }
        org.junit.jupiter.api.Assumptions.assumeTrue(made == 0, "no mkfifo to make one with");
        var s = new DetachRoute.AgentStart("org.fornax4j.server-0.0", 0, fifo, 0, new FakeHost());
        String tail = assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), s::tail);
        assertEquals("(it isn't a file)", tail);
    }

    @Test
    @EnabledOnOs(value = OS.MAC, disabledReason = "launchd is macOS's")
    void onARealMacAnAgentNobodyInstalledIsntFound() {
        assertFalse(DetachRoute.agentInstalled("org.fornax4j.server-test-not-installed-1193",
                DetachRoute.Host.REAL));
        assertEquals(DetachRoute.Kind.SESSION, DetachRoute.choose(System.getProperty("os.name"), "test-1193", true,
                null, Path.of("/d"), DetachRoute.Host.REAL).kind());
    }
}
