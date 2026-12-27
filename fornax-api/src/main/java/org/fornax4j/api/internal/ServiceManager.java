package org.fornax4j.api.internal;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The account's service manager, as the shared server meets it: the systemd user unit ({@code fornax4j-<line>.service})
 * or launchd agent ({@code org.fornax4j.server-<line>}) installed for a compatibility line (#1190), the transient units
 * {@code fornax server --detach} starts through {@code systemd-run --user}, and the commands that ask and stop them.
 * fornax-cli's {@code DetachRoute} starts the server through them; {@code SharedServer.stop()} stops it through them,
 * so the manager doesn't start it again at once. What they ask of the machine goes through a {@link Host}, the seam
 * the tests put a stand-in in, as they can't count on a systemd or a launchd, nor touch the user's own.
 */
public final class ServiceManager {
    private ServiceManager() {}

    /** Where {@code systemctl} is, the paths systemd installs it at. */
    public static final List<Path> SYSTEMCTL = List.of(Path.of("/usr/bin/systemctl"), Path.of("/bin/systemctl"));

    /** Where {@code launchctl} is, on macOS. */
    public static final Path LAUNCHCTL = Path.of("/bin/launchctl");

    /** How long a short command (systemctl show or stop, launchctl print or kill) may take before it counts as failed. */
    public static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(30);

    /** A short command's end: its code and what it said, stdout and stderr together. */
    public record Done(int code, String out) {}

    /** What the service manager's commands ask of the machine. */
    public interface Host {
        /** Runs a short command to its end ({@link ServiceManager#run}); one that can't start is code 127. */
        Done run(List<String> cmd);

        /** Whether {@code p} is an executable file. */
        boolean isExecutable(Path p);

        /** {@code /proc/<pid>/cgroup}, or "" when it can't be read (gone, or not Linux). */
        String cgroup(long pid);

        /** This process's user id. */
        int uid();

        /** The machine itself. */
        Host REAL = new Host() {
            @Override public Done run(List<String> cmd) { return ServiceManager.run(cmd, COMMAND_TIMEOUT); }

            @Override public boolean isExecutable(Path p) { return Files.isRegularFile(p) && Files.isExecutable(p); }

            @Override public String cgroup(long pid) {
                try { return Files.readString(Path.of("/proc", Long.toString(pid), "cgroup")); }
                catch (IOException e) { return ""; }
            }

            @Override public int uid() { return StrictModes.processUid(); }
        };
    }

    /**
     * Runs {@code cmd} to its end, stdin from {@code /dev/null}, its stdout and stderr together, read beside the wait
     * so one that hangs (a bus that doesn't answer) is ended at {@code timeout}: code 124 then, 127 for one that
     * couldn't start, 130 for an interrupted wait (the thread's interrupt status set again).
     */
    public static Done run(List<String> cmd, Duration timeout) {
        Process p;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null"))).start();
        } catch (IOException e) {
            return new Done(127, e.getMessage());
        }
        var out = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            try { out.complete(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8)); }
            catch (IOException e) { out.complete(""); }
        });
        try {
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return new Done(124, "timed out after " + timeout.toSeconds() + " s");
            }
            return new Done(p.exitValue(), out.get());
        } catch (ExecutionException e) {
            return new Done(127, e.getMessage());
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            return new Done(130, "interrupted");
        }
    }

    /** The first of {@code paths} that is executable, else null. */
    public static Path first(List<Path> paths, Host h) {
        for (Path p : paths) if (h.isExecutable(p)) return p;
        return null;
    }

    /** The installed user unit of {@code line} (#1190). */
    public static String userUnit(String line) { return "fornax4j-" + line + ".service"; }

    /** The installed launchd agent's label of {@code line} (#1190). */
    public static String agentLabel(String line) { return "org.fornax4j.server-" + line; }

    /** Whether {@code /proc/<pid>/cgroup}'s text {@code cgroup} puts the process in the unit {@code unit}. */
    public static boolean inUnit(String cgroup, String unit) {
        for (String l : cgroup.lines().toList())
            if (l.endsWith("/" + unit) || l.contains("/" + unit + "/")) return true;
        return false;
    }

    /**
     * A Fornax4j unit's name: the installed one of a line ({@link #userUnit}, {@code fornax4j-0.4.service}) or a
     * transient one {@code --detach} names ({@code fornax4j-0.4-0123abcd.service}, {@code dev} for a build without a
     * line).
     */
    private static final Pattern FORNAX_UNIT = Pattern.compile("fornax4j-[A-Za-z0-9._-]+\\.service");

    /**
     * The Fornax4j unit of the user {@code uid}'s own systemd ({@code user@<uid>.service}) that {@code cgroup}, a
     * process's {@code /proc/<pid>/cgroup}, puts it in, directly: its cgroup's last part is the unit, as for a
     * unit's main process. Null for any other cgroup, a desktop app's scope or another user's manager among them.
     */
    public static String fornaxUnit(String cgroup, int uid) {
        String manager = "/user@" + uid + ".service/";
        for (String l : cgroup.lines().toList()) {
            int colon = l.lastIndexOf(':');
            String path = colon < 0 ? l : l.substring(colon + 1);
            if (!path.contains(manager)) continue;
            String last = path.substring(path.lastIndexOf('/') + 1);
            if (FORNAX_UNIT.matcher(last).matches()) return last;
        }
        return null;
    }

    /** The top-level {@code key = value} lines of {@code launchctl print}, a tab in; a nested section's are deeper. */
    public static Map<String, String> launchdProperties(String out) {
        Map<String, String> m = new HashMap<>();
        for (String l : out.lines().toList()) {
            if (!l.startsWith("\t") || l.startsWith("\t\t")) continue;
            int eq = l.indexOf(" = ");
            if (eq > 0) m.putIfAbsent(l.substring(1, eq).strip(), l.substring(eq + 3).strip());
        }
        return m;
    }

    /** {@code launchctl print gui/<uid>/<label>}'s top-level properties; null when it isn't loaded, as its code says. */
    public static Map<String, String> agentState(String label, Host h) {
        Done d = h.run(List.of(LAUNCHCTL.toString(), "print", "gui/" + h.uid() + "/" + label));
        return d.code() == 0 ? launchdProperties(d.out()) : null;
    }
}
