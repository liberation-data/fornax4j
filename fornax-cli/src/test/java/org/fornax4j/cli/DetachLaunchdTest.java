package org.fornax4j.cli;

import org.fornax4j.api.ServerDiscovery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code fornax server --detach} through a real launchd agent (#1197): a test agent, bootstrapped into the user's GUI
 * domain and booted out after each test, pass or fail, runs the installed {@code bin/fornax} as the installers' agent
 * would, so the route's {@code launchctl print} parsing and its {@code kickstart} meet the real launchd, and the server
 * it finds is attested and known as the agent's by its pid. Only with {@code FORNAX_TEST_LAUNCHD=1} on a Mac, as it
 * loads an agent into the user's own launchd: a developer's Mac and CI skip it.
 *
 * <p>The agent is the one the route looks for, {@code org.fornax4j.server-0.0}: a test build has no line, so the
 * command is given one no release has ({@link DetachRoute#LINE_PROPERTY}). A test finding that agent loaded already
 * skips rather than touch it, unless it is a run of this test's left behind ({@link #leftByThisTest}). A plain
 * {@code --detach} uses the default data directory, so the command's JVM is given a home of the test's
 * ({@code -Duser.home} through {@code JAVA_OPTS}, a {@link TestAccountHome} file there, and its jar in
 * {@code FORNAX_CLI_LIB}): the default is then under the test's folder, and
 * {@code FORNAX_DATA_DIR} names that same folder too, so that a home not taken would make the route a session's in the
 * test's folder, failing the test, rather than reach the user's data directory.
 */
@EnabledOnOs(value = OS.MAC, disabledReason = "launchd is macOS's")
@EnabledIfEnvironmentVariable(named = "FORNAX_TEST_LAUNCHD", matches = "1",
        disabledReason = "it loads an agent into the user's launchd: FORNAX_TEST_LAUNCHD=1 runs it")
class DetachLaunchdTest {
    /** A line no release has, so the label is no installer's. */
    static final String LINE = "0.0";
    static final String LABEL = DetachRoute.agentLabel(LINE);

    @TempDir Path tmp;

    private final DetachRoute.Host host = DetachRoute.Host.REAL;
    private String target;

    /** Whether this test bootstrapped the agent, so it is booted out after the test. */
    private boolean loaded;

    /** The pids of servers this test's agent ran, stopped after the test if still running. */
    private final List<Long> servers = new ArrayList<>();

    @BeforeEach
    void noAgentOfAnotherByTheLabel() {
        target = "gui/" + host.uid() + "/" + LABEL;
        assumeTrue(launchctl("print", "gui/" + host.uid()).code() == 0,
                "no GUI domain for this user: nobody is logged in at the screen");
        var left = DetachRoute.agentState(LABEL, host);
        if (left != null && leftByThisTest(left.get("path"))) launchctl("bootout", target);   // stops its run too
        assumeFalse(launchctl("print", target).code() == 0, LABEL + " is loaded, not by this test: left alone");
    }

    /**
     * Whether the agent's plist, launchd's {@code path}, is one {@link #bootstrap} wrote into a {@link TempDir}: a run
     * stopped before {@link #removeTheAgent} (Gradle's Ctrl-C, say) leaves the agent loaded until logout, and every
     * later run would skip; such a leftover is booted out, while an agent by the label from anywhere else is left
     * alone.
     */
    static boolean leftByThisTest(String plist) {
        if (plist == null) return false;
        Path p = Path.of(plist), dir = p.getParent();
        return p.getFileName().toString().equals(LABEL + ".plist") && dir != null && dir.getFileName() != null
                && dir.getFileName().toString().startsWith("junit");
    }

    @AfterEach
    void removeTheAgent() throws Exception {
        if (!loaded) return;
        var s = DetachRoute.agentState(LABEL, host);
        if (s != null && s.get("pid") != null) servers.add(Long.parseLong(s.get("pid")));
        ServerDiscovery.read(ServerDiscovery.file(data())).ifPresent(r -> servers.add(r.pid()));
        launchctl("bootout", target);   // stops a run still going, as SIGTERM
        for (long pid : servers) ProcessHandle.of(pid).ifPresent(p -> {
            p.destroy();
            try { p.onExit().get(20, TimeUnit.SECONDS); }
            catch (Exception e) { p.destroyForcibly(); }
        });
    }

    static DetachRoute.Done launchctl(String... args) {
        var cmd = new ArrayList<>(List.of("/bin/launchctl"));
        cmd.addAll(List.of(args));
        return DetachRoute.Host.REAL.run(cmd);
    }

    /** The test's home, whose default data directory the agent's server and the command use. */
    Path home() { return tmp.resolve("home"); }

    Path data() { return ServerDiscovery.defaultDataDir("Mac OS X", n -> null, home().toString()); }

    Path launcher() {
        Path p = LauncherTest.install().resolve("bin/fornax").toAbsolutePath();
        assertTrue(Files.isExecutable(p), p + " is installed (installDist)");
        return p;
    }

    /** Where the agent's stderr goes: the log the route names. */
    Path agentErr() { return tmp.resolve("agent.err"); }

    /**
     * Writes the agent's plist, running {@code program}, and bootstraps it: loaded, not run, as it has no
     * {@code RunAtLoad}; and no {@code KeepAlive}, so a {@code kill} stops it for good.
     */
    void bootstrap(List<String> program) throws Exception {
        var xml = new StringBuilder("""
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                <plist version="1.0"><dict>
                """);
        xml.append("<key>Label</key>").append(string(LABEL)).append('\n');
        xml.append("<key>ProgramArguments</key><array>");
        for (String a : program) xml.append(string(a));
        xml.append("</array>\n<key>EnvironmentVariables</key><dict>");
        TestAccountHome.point(home(), home());
        Map<String, String> env = Map.of("JAVA_HOME", System.getProperty("java.home"),
                "JAVA_OPTS", "-Duser.home=" + home(),
                "FORNAX_CLI_LIB", TestAccountHome.lib(tmp, LauncherTest.install()).toString(),
                "HF_HUB_CACHE", Files.createDirectories(tmp.resolve("hub")).toString(), "HF_HUB_OFFLINE", "1");
        for (var e : env.entrySet())
            xml.append("<key>").append(e.getKey()).append("</key>").append(string(e.getValue()));
        xml.append("</dict>\n<key>StandardOutPath</key>").append(string(tmp.resolve("agent.out").toString()));
        xml.append("\n<key>StandardErrorPath</key>").append(string(agentErr().toString()));
        xml.append("\n</dict></plist>\n");
        Path plist = Files.writeString(tmp.resolve(LABEL + ".plist"), xml);
        var d = launchctl("bootstrap", "gui/" + host.uid(), plist.toString());
        loaded = d.code() == 0;
        assertEquals(0, d.code(), d.out());
        var s = DetachRoute.agentState(LABEL, host);
        assertNotNull(s);
        assertEquals("not running", s.get("state"), "no RunAtLoad");
        assertEquals(0, DetachRoute.runs(s));
    }

    private static String string(String s) {
        return "<string>" + s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") + "</string>";
    }

    /** {@code bin/fornax server --detach}, plain, with the test's home and line. */
    DetachTest.Run detach() throws Exception {
        var pb = ChildJvm.builder(tmp);
        pb.command().clear();
        pb.command().addAll(List.of(launcher().toString(), "server", "--detach"));
        pb.environment().keySet().removeAll(List.of("FORNAX_JAVA", "FORNAX_OPTS", Detach.CHILD_ENV));
        TestAccountHome.point(home(), home());
        pb.environment().put("FORNAX_CLI_LIB", TestAccountHome.lib(tmp, LauncherTest.install()).toString());
        pb.environment().put("JAVA_HOME", System.getProperty("java.home"));
        pb.environment().put("JAVA_OPTS", "-Duser.home=" + home() + " -D" + DetachRoute.LINE_PROPERTY + "=" + LINE);
        pb.environment().put(ServerDiscovery.DATA_DIR_ENV, data().toString());
        Path out = Files.createTempFile(tmp, "stdout", ".txt"), err = Files.createTempFile(tmp, "stderr", ".txt");
        pb.redirectErrorStream(false).redirectOutput(out.toFile()).redirectError(err.toFile());
        long t0 = System.nanoTime();
        Process p = pb.start();
        try {
            assertTrue(p.waitFor(3, TimeUnit.MINUTES), "fornax server --detach ended");
            return new DetachTest.Run(p.exitValue(), Files.readString(out), Files.readString(err),
                    Duration.ofNanos(System.nanoTime() - t0));
        } finally {
            p.destroyForcibly();
        }
    }

    @Test
    void aPlainDetachKickstartsTheAgentAndKnowsItsServerByItsPid() throws Exception {
        bootstrap(List.of(launcher().toString(), "server", "--data-dir", data().toString(), "--port", "0"));
        DetachTest.Run run = detach();
        assertEquals(0, run.code(), run::toString);
        var s = ServerDiscovery.find(data()).orElseThrow(() -> new AssertionError(run));   // it attests
        servers.add(s.pid());
        assertEquals(List.of(s.openAiBase().toString(), "pid " + s.pid()), run.out().lines().toList());
        assertTrue(run.err().contains("[fornax] serving at " + s.openAiBase() + " (pid " + s.pid() + "), detached as "
                + "the launchd agent " + LABEL + "; its log is " + agentErr() + "; kill " + s.pid() + " stops it"),
                run::toString);
        var state = DetachRoute.agentState(LABEL, host);
        assertEquals("running", state.get("state"));
        assertEquals(Long.toString(s.pid()), state.get("pid"), "the agent's own process");
        assertEquals(1, DetachRoute.runs(state));
        assertTrue(Files.readString(agentErr()).contains("serving an OpenAI-compatible API"), "its log, as named");

        // a second one finds it serving, before any kickstart, and names it
        DetachTest.Run second = detach();
        assertEquals(Server.ALREADY_RUNNING, second.code(), second::toString);
        assertTrue(second.err().contains("a Fornax4j server is already running at " + s.url() + " (pid " + s.pid()
                + ")"), second::toString);
        assertEquals("", second.out());
        state = DetachRoute.agentState(LABEL, host);
        assertEquals(Long.toString(s.pid()), state.get("pid"), "the first untouched");
        assertEquals(1, DetachRoute.runs(state), "not run again");

        // stopped as the serving line says, then booted out: no server, no agent
        var kill = new ProcessBuilder("/bin/kill", Long.toString(s.pid())).redirectErrorStream(true).start();
        assertEquals(0, kill.waitFor());
        ProcessHandle.of(s.pid()).ifPresent(p -> p.onExit().orTimeout(30, TimeUnit.SECONDS).join());
        state = DetachRoute.agentState(LABEL, host);
        assertEquals("not running", state.get("state"));
        assertNull(state.get("pid"));
        assertTrue(ServerDiscovery.find(data()).isEmpty());
        assertEquals(0, launchctl("bootout", target).code());
        loaded = false;
        assertNotEquals(0, launchctl("print", target).code(), "booted out");
        assertFalse(launchctl("list").out().contains(LABEL));
        assertFalse(ProcessHandle.of(s.pid()).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void anAgentWhoseProgramFailsIsSaidWithItsCodeAtOnce() throws Exception {
        bootstrap(List.of("/usr/bin/false"));
        DetachTest.Run run = detach();
        assertEquals(1, run.code(), run::toString);
        assertTrue(run.err().contains("the detached server (the launchd agent " + LABEL + ") exited with code 1 before "
                + "serving; the end of its log, " + agentErr() + ":"), run::toString);
        assertEquals("", run.out());
        assertTrue(run.took().compareTo(Duration.ofSeconds(30)) < 0, "not the 120 s wait: " + run.took());
        assertEquals(OptionalInt.of(1), DetachRoute.lastExit(DetachRoute.agentState(LABEL, host)));
    }

    @Test
    void anAgentEndedByASignalIsSaidAtOnce() throws Exception {
        // launchd gives such a run no exit code, only its signal: a crash before serving fails the wait at once
        bootstrap(List.of("/bin/sh", "-c", "kill -9 $$"));
        DetachTest.Run run = detach();
        assertEquals(1, run.code(), run::toString);
        assertTrue(run.err().contains("the detached server (the launchd agent " + LABEL + ") exited with code 137 "
                + "before serving"), run::toString);
        assertTrue(run.took().compareTo(Duration.ofSeconds(30)) < 0, "not the 120 s wait: " + run.took());
    }
}
