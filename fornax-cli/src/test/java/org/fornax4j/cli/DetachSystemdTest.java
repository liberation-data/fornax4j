package org.fornax4j.cli;

import org.fornax4j.api.ServerDiscovery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax server --detach} through a real {@code systemd-run --user} (#1193): the server leaves the cgroup of
 * the process that started it, for a transient unit of the user's manager, and stopping the unit stops it and leaves no
 * unit behind. Only with {@code FORNAX_TEST_SYSTEMD=1} on a machine whose user manager the route would take, as it
 * starts a unit under the user's own systemd: CI without one skips it.
 */
@EnabledIf("userSystemd")
class DetachSystemdTest {
    @TempDir Path tmp;

    /** The unit the test started, stopped after it, pass or fail. */
    private String unit;

    static boolean userSystemd() {
        return "1".equals(System.getenv("FORNAX_TEST_SYSTEMD"))
                && System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).startsWith("linux")
                && DetachRoute.systemdRunAvailable(DetachRoute.Host.REAL);
    }

    @AfterEach
    void stopTheUnit() throws Exception {
        if (unit != null) systemctl("stop", unit);
    }

    Path data() { return tmp.resolve("data"); }

    static DetachRoute.Done systemctl(String... args) {
        var cmd = new java.util.ArrayList<>(List.of("systemctl", "--user"));
        cmd.addAll(List.of(args));
        return DetachRoute.Host.REAL.run(cmd);
    }

    @Test
    void theServerRunsInATransientUnitOutsideItsStartersCgroupAndStopsWithIt() throws Exception {
        String key = "sk-systemd-test-1193";
        var pb = ChildJvm.builder(tmp, Main.class.getName());   // the route as the machine has it, not forced
        pb.command().addAll(List.of("server", "--port", "0", "--detach", "--api-key=" + key));
        // one of the user's systemd's own variables, which this starter hasn't: the unit mustn't take it from there
        String managers = systemctl("show-environment").out().lines().map(l -> l.substring(0, Math.max(0,
                l.indexOf('=')))).filter(n -> n.matches("[A-Z][A-Z0-9_]*") && !Set.of("HOME", "PATH", "LANG", "USER",
                "LOGNAME", "SHELL", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS").contains(n)).findFirst()
                .orElse(null);
        if (managers != null) pb.environment().remove(managers);
        Path errFile = tmp.resolve("stderr.txt");
        pb.redirectErrorStream(false).redirectError(errFile.toFile())
                .redirectOutput(tmp.resolve("stdout.txt").toFile());
        Process p = pb.start();
        assertTrue(p.waitFor(3, TimeUnit.MINUTES));
        String err = Files.readString(errFile);
        var named = Pattern.compile("detached as (fornax4j-[\\w.-]+\\.service)").matcher(err);
        if (named.find()) unit = named.group(1);
        assertEquals(0, p.exitValue(), err);
        assertEquals(DetachRoute.transientUnit(DetachRoute.line(), data().toAbsolutePath()), unit, err);
        assertTrue(err.contains("systemctl --user stop " + unit + " stops it"), err);

        var s = ServerDiscovery.find(data()).orElseThrow(() -> new AssertionError(err));
        String cgroup = Files.readString(Path.of("/proc", Long.toString(s.pid()), "cgroup")).strip();
        String ours = Files.readString(Path.of("/proc/self/cgroup")).strip();
        assertTrue(cgroup.endsWith("/" + unit), cgroup);
        assertNotEquals(ours, cgroup);
        assertFalse(cgroup.startsWith(ours.substring(ours.indexOf("::") + 2) + "/"), cgroup + " under " + ours);
        // the key reached it by its environment, through systemd-run's own, never a command line
        String cmdline = Files.readString(Path.of("/proc", Long.toString(s.pid()), "cmdline"));
        assertFalse(cmdline.contains(key), cmdline);
        List<String> env = List.of(Files.readString(Path.of("/proc", Long.toString(s.pid()), "environ")).split("\0"));
        assertTrue(env.contains("FORNAX_API_KEY=" + key));
        if (managers != null)
            assertTrue(env.stream().noneMatch(e -> e.startsWith(managers + "=")), managers + " came from the manager");
        // the starter let go of its systemd-run with SIGTERM as it exited, and that left the unit running
        Thread.sleep(1000);
        assertEquals("active", systemctl("show", "-p", "ActiveState", "--value", unit).out().strip());
        assertEquals(s.pid(), ServerDiscovery.find(data()).orElseThrow().pid());
        // its output in server.log, as a session's
        Path log = ServerDiscovery.hostDir(data().toAbsolutePath()).resolve(Detach.LOG_NAME);
        assertTrue(Files.readString(log).contains("serving an OpenAI-compatible API"), Files.readString(log));
        assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(log));

        assertEquals(0, systemctl("stop", unit).code());
        var server = ProcessHandle.of(s.pid());
        if (server.isPresent()) server.get().onExit().get(30, TimeUnit.SECONDS);
        String left = systemctl("list-units", "--all", "--plain", "--no-legend", "fornax4j-*").out();
        assertFalse(left.contains(unit), left);
        unit = null;
    }
}
