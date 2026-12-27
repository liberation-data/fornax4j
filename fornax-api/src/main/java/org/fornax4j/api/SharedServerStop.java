package org.fornax4j.api;

import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.SharedServer.Environment;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.api.SharedServer.StopResult.Outcome;
import org.fornax4j.api.SharedServerException.ServerBusy;
import org.fornax4j.api.SharedServerException.StartTimedOut;
import org.fornax4j.api.internal.ServiceManager;
import org.fornax4j.api.internal.ServiceManager.Done;
import org.fornax4j.api.internal.ServiceManager.Host;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * {@link SharedServer#stop(SharedServer.Options)}'s work (#1383): the server found and proved as connect proves it,
 * then stopped through the account's service manager when it runs under one, else by SIGTERM to its pid, and waited
 * for. What it asks of the service manager goes through a {@link Host}, so the tests put a stand-in there.
 */
final class SharedServerStop {
    private SharedServerStop() {}

    /** The least the wait for the server to end is given, however much of the timeout finding it took. */
    static final Duration MIN_WAIT = Duration.ofSeconds(5);

    /** How long, once the process has ended, its {@code server.json} is looked at again before it counts as left. */
    static final Duration FILE_GRACE = Duration.ofSeconds(2);

    static StopResult stop(SharedServer.Options o, Environment env, Host h) {
        long deadline = System.nanoTime() + o.timeout().toNanos();
        Path data;
        try {
            data = SharedServer.dataDir(o, env);
        } catch (RuntimeException e) {   // a shared server's config that isn't taken, or no account home
            return couldnt(0, "couldn't find the shared server's data directory: " + e.getMessage());
        }
        RunningServer s;
        try {
            s = SharedServer.find(data, o.timeout(), deadline).orElse(null);
        } catch (ServerBusy e) {
            return couldnt(e.pid(), "the Fornax4j server at " + e.url() + " (pid " + e.pid() + ") is running for " + data
                    + " but didn't prove itself within " + seconds(o.timeout()) + ", too busy to answer; it wasn't "
                    + "stopped, as nothing is stopped that hasn't proved it is the server: try again");
        } catch (StartTimedOut e) {
            return couldnt(0, "a Fornax4j server is starting for " + data + " and hadn't served within "
                    + seconds(o.timeout()) + "; it wasn't stopped: try again once it serves");
        } catch (SharedServerException e) {   // interrupted
            return couldnt(0, e.getMessage());
        }
        if (s == null) return notRunning(data);
        long pid = s.pid();
        String who = "the Fornax4j server at " + s.url() + " (pid " + pid + ")";
        if (pid == ProcessHandle.current().pid())
            return couldnt(pid, who + " is this process; it stops as this app does");
        if (windows(env.osName()))
            return couldnt(pid, "stopping " + who + " isn't available on Windows yet: stop it where it runs (Ctrl-C in "
                    + "its window)");
        Optional<ProcessHandle> found = ProcessHandle.of(pid);
        // proved again now that the handle names the process: a server that stopped since, its pid given to another
        // process, doesn't prove itself, and the handle, which knows its process's start, signals no later one
        if (found.isEmpty() || !ServerDiscovery.answers(s, x -> found.get().isAlive(), ServerDiscovery.HEALTH_TIMEOUT))
            return found.isPresent() && found.get().isAlive()
                    ? couldnt(pid, who + " didn't prove itself a second time; it wasn't stopped: try again")
                    : new StopResult(Outcome.NOT_RUNNING, pid, who + " had stopped already");
        ProcessHandle server = found.get();

        String how;
        Via via = via(s, env.osName(), h);
        if (via != null) {
            Done d = h.run(via.command());
            if (d.code() != 0)
                return couldnt(pid, String.join(" ", via.command()) + " exited with code " + d.code()
                        + (d.out().isBlank() ? "" : ": " + d.out().strip()) + "; " + who + " wasn't stopped");
            how = "through " + via.name() + " (" + String.join(" ", via.command().subList(1, via.command().size()))
                    + ")";
        } else {
            if (!server.destroy() && server.isAlive())
                return couldnt(pid, "couldn't send SIGTERM to " + who);
            how = "by SIGTERM";
        }

        long left = Math.max(deadline - System.nanoTime(), MIN_WAIT.toNanos());
        try {
            server.onExit().get(left, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            return couldnt(pid, who + " was asked to stop " + how + ", but hadn't ended within "
                    + seconds(Duration.ofNanos(left)) + ": it may still be finishing a model's load or call, so look "
                    + "again soon; nothing more forceful was sent");
        } catch (ExecutionException e) {
            return couldnt(pid, who + " was asked to stop " + how + ", but its end couldn't be waited for: "
                    + e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return couldnt(pid, who + " was asked to stop " + how + "; the wait for it to end was interrupted");
        }
        Path file = ServerDiscovery.file(data);
        long fileDeadline = System.nanoTime() + FILE_GRACE.toNanos();
        while (names(file, s)) {
            if (System.nanoTime() - fileDeadline >= 0)
                return new StopResult(Outcome.STOPPED, pid, "stopped " + who + " " + how + "; it left its "
                        + "server.json behind, which apps pass over and the next server replaces");
            try { Thread.sleep(SharedServer.POLL); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return new StopResult(Outcome.STOPPED, pid, "stopped " + who + " " + how);
    }

    /** The command that stops the server through its service manager, and the unit or agent it names. */
    record Via(String name, List<String> command) {}

    /**
     * How the account's service manager stops {@code s}, or null when it doesn't run under one: on Linux, a Fornax4j
     * unit of the user's own systemd its cgroup puts it in ({@link ServiceManager#fornaxUnit}); on macOS, the launchd
     * agent of its version line ({@link ServiceManager#agentLabel}) whose pid it is. Null too when the manager's
     * command isn't there, when SIGTERM is what's left.
     */
    static Via via(RunningServer s, String osName, Host h) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("linux")) {
            String unit = ServiceManager.fornaxUnit(h.cgroup(s.pid()), h.uid());
            Path systemctl = ServiceManager.first(ServiceManager.SYSTEMCTL, h);
            if (unit == null || systemctl == null) return null;
            // --no-block: the stop queued, and its end waited for below, up to the timeout, not systemctl's own wait,
            // which a server finishing a model's call outlasts, its stop going on after systemctl is ended
            return new Via("the user unit " + unit,
                    List.of(systemctl.toString(), "--user", "stop", "--no-block", unit));
        }
        if (os.startsWith("mac")) {
            String line = CompatibilityLine.of(s.version()).orElse(null);
            if (line == null || !h.isExecutable(ServiceManager.LAUNCHCTL)) return null;
            String label = ServiceManager.agentLabel(line);
            Map<String, String> state = ServiceManager.agentState(label, h);
            if (state == null || !Long.toString(s.pid()).equals(state.get("pid"))) return null;
            return new Via("the launchd agent " + label, List.of(ServiceManager.LAUNCHCTL.toString(), "kill",
                    "SIGTERM", "gui/" + h.uid() + "/" + label));
        }
        return null;
    }

    /**
     * Not running: no server proved itself for {@code data}. A {@code server.json} naming a live process that didn't
     * prove itself is said, as it was left alone.
     */
    private static StopResult notRunning(Path data) {
        Optional<RunningServer> listed = ServerDiscovery.read(ServerDiscovery.file(data));
        String also = listed.filter(l -> ServerDiscovery.alive(l.pid())).map(l -> "; its server.json names pid "
                + l.pid() + ", which didn't prove it is the server, so it was left alone").orElse("");
        return new StopResult(Outcome.NOT_RUNNING, 0, "no Fornax4j server is running for " + data + also);
    }

    /** Whether {@code file} still names {@code s}, as its server left it. */
    private static boolean names(Path file, RunningServer s) {
        return ServerDiscovery.read(file).filter(r -> r.pid() == s.pid() && r.port() == s.port()).isPresent();
    }

    private static StopResult couldnt(long pid, String reason) {
        return new StopResult(Outcome.COULD_NOT_STOP, pid, reason);
    }

    private static boolean windows(String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).startsWith("windows");
    }

    private static String seconds(Duration d) {
        long s = Math.max(1, (d.toMillis() + 999) / 1000);
        return s + " s";
    }
}
