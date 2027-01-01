package org.fornax4j.cli;

import org.fornax4j.api.CompatibilityLine;
import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.internal.StrictModes;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How {@code fornax server --detach}'s server leaves the process that started it (#1193), so that every caller, an app
 * starting the shared server (#939) included, has one wait and one error path ({@link Detach#start}) whichever way it
 * went. The first that this machine has, in order ({@link #choose}):
 * <ol>
 *   <li>the service installed for this compatibility line (#1190): on Linux the systemd user unit
 *       {@code fornax4j-<line>.service}, started with {@code systemctl --user start}; on macOS the launchd agent
 *       {@code org.fornax4j.server-<line>}, started with {@code launchctl kickstart}. Only for a plain
 *       {@code fornax server --detach} ({@link #plain}): a unit runs the server as it was installed to, so the options
 *       of this command can't reach it;
 *   <li>on Linux, a transient unit of the user's systemd, through {@code systemd-run --user} ({@link #systemdRun}):
 *       the server in a cgroup of its own, under the user's manager, rather than in its starter's, so stopping a
 *       desktop app's scope doesn't take it along;
 *   <li>a session of its own ({@link Detach#command}): {@code nohup}, and {@code setsid()} in the child.
 * </ol>
 * The route is chosen through a {@link Host}, what this asks of the machine, so the choice and the commands are tested
 * without a systemd or a launchd.
 */
final class DetachRoute {
    private DetachRoute() {}

    /** The ways out, in the order they are tried. */
    enum Kind { USER_UNIT, LAUNCHD_AGENT, SYSTEMD_RUN, SESSION }

    /** The route chosen: its kind, and the unit or the agent's label it goes through (null for a session). */
    record Route(Kind kind, String name) {}

    /**
     * The system property that sets the route: {@code session} for a session of its own whatever the machine has, as
     * the tests of that route need on a machine with systemd; {@code auto}, or unset, for the order above. Internal,
     * for tests, so not in the guide. Read and cleared at {@link Detach#init}, so no worker JVM is given it; a child
     * still has it when it came on the JVM's command line or in {@code JAVA_OPTS}, as its JVM options are copied
     * ({@link Detach#jvmOptions}) and its environment passed on, but a child serves rather than detaches, so it is
     * read there only to be cleared.
     */
    static final String ROUTE_PROPERTY = "fornax.detach.route";

    /**
     * The system property that gives the build the compatibility line, as a version ({@code 0.0}), whose installed
     * unit or agent is looked for, in place of its own ({@link #line}): the tests of a real launchd agent
     * ({@code DetachLaunchdTest}) give the installed build they run one no release has, whose label no installer gives
     * a real agent. It wins over a release's own version too, as that installed build has one. Internal, for tests,
     * so not in the guide; read and cleared at {@link Detach#init}, as {@link #ROUTE_PROPERTY} is, and read as
     * {@link CompatibilityLine#of} reads a version, so one it can't read is no line at all.
     */
    static final String LINE_PROPERTY = "fornax.detach.line";

    /** The first systemd whose {@code systemd-run --setenv=NAME} takes the value from its own environment. */
    static final int SYSTEMD_MIN = 250;

    /** Where systemd's commands are, the paths systemd installs them at. */
    private static final List<Path> SYSTEMD_RUN = List.of(Path.of("/usr/bin/systemd-run"), Path.of("/bin/systemd-run"));
    private static final List<Path> SYSTEMCTL = List.of(Path.of("/usr/bin/systemctl"), Path.of("/bin/systemctl"));
    private static final List<Path> JOURNALCTL = List.of(Path.of("/usr/bin/journalctl"), Path.of("/bin/journalctl"));
    private static final Path LAUNCHCTL = Path.of("/bin/launchctl");

    /**
     * What choosing and taking a route asks of the machine: the seam the tests put a fake in, as they can't count on
     * a systemd or a launchd, nor start a real unit for each case.
     */
    interface Host {
        /** An environment variable of this process, or null. */
        String env(String name);

        /** Whether {@code p} is an executable file. */
        boolean isExecutable(Path p);

        /** Whether {@code p} is a socket, not through a link. */
        boolean isSocket(Path p);

        /** Runs a short command to its end, its stdout and stderr together; a command that can't start is code 127. */
        Done run(List<String> cmd);

        /** Starts a long-lived one (systemd-run, which waits for the server). */
        Process start(ProcessBuilder pb) throws IOException;

        /** {@code /proc/<pid>/cgroup}, or "" when it can't be read (gone, or not Linux). */
        String cgroup(long pid);

        /** This process's user id. */
        int uid();

        /** The machine itself. */
        Host REAL = new Host() {
            @Override public String env(String name) { return System.getenv(name); }

            @Override public boolean isExecutable(Path p) { return Files.isRegularFile(p) && Files.isExecutable(p); }

            @Override public boolean isSocket(Path p) {
                // "other": not a file, folder or link; a socket where systemd puts one
                try { return Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther(); }
                catch (IOException e) {
                    return false;
                }
            }

            @Override public Done run(List<String> cmd) {
                try {
                    Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                            .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null"))).start();
                    // read beside the wait, so one that hangs (a bus that doesn't answer) is ended at the timeout
                    var out = new java.util.concurrent.CompletableFuture<String>();
                    Thread.ofVirtual().start(() -> {
                        try { out.complete(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8)); }
                        catch (IOException e) { out.complete(""); }
                    });
                    if (!p.waitFor(COMMAND_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                        p.destroyForcibly();
                        return new Done(124, "timed out after " + COMMAND_TIMEOUT.toSeconds() + " s");
                    }
                    return new Done(p.exitValue(), out.get());
                } catch (IOException | java.util.concurrent.ExecutionException e) {
                    return new Done(127, e.getMessage());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return new Done(130, "interrupted");
                }
            }

            @Override public Process start(ProcessBuilder pb) throws IOException { return pb.start(); }

            @Override public String cgroup(long pid) {
                try { return Files.readString(Path.of("/proc", Long.toString(pid), "cgroup")); }
                catch (IOException e) { return ""; }
            }

            @Override public int uid() { return StrictModes.processUid(); }
        };
    }

    /** A short command's end: its code and what it said. */
    record Done(int code, String out) {}

    /** How long a short command (systemctl show, launchctl print) may take before it counts as failed. */
    static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(30);

    /** This build's compatibility line, or null for one built without a version, whose units nothing installs. */
    static String line() { return line(null); }

    /** The line of the version {@code given} ({@link #LINE_PROPERTY}'s value), else {@link #line()}: null for none. */
    static String line(String given) {
        return CompatibilityLine.of(given != null ? given : DetachRoute.class.getPackage().getImplementationVersion())
                .orElse(null);
    }

    /** The installed user unit of {@code line} (#1190). */
    static String userUnit(String line) { return "fornax4j-" + line + ".service"; }

    /** The installed launchd agent's label of {@code line} (#1190). */
    static String agentLabel(String line) { return "org.fornax4j.server-" + line; }

    /**
     * The transient unit's name for the data directory {@code data}: {@code fornax4j-<line>-<8 hex digits of the
     * directory's SHA-256>.service}, {@code dev} for the line of a build without one. One name per data directory, not
     * per start: the server's own lock already allows one server for a directory, and the name makes a second start
     * meanwhile join the first ({@link SystemdRunStart#exited}) and wait for its server, then exit 3 naming it, as a
     * second session's start does, rather than start a server only for the lock to refuse it; and the same
     * {@code systemctl --user stop} stops it each time. A stopped or failed one
     * leaves no unit behind to collide with, as it is started with {@code --collect}. Never the installed unit's name,
     * which has no hash.
     */
    static String transientUnit(String line, Path data) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256")
                    .digest(data.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
            return "fornax4j-" + (line == null ? "dev" : line) + "-" + HexFormat.of().formatHex(h, 0, 4) + ".service";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // every JDK has SHA-256
        }
    }

    /**
     * Whether {@code a} is a plain {@code fornax server --detach}, which an installed unit or agent can serve: no
     * option but {@code --wait} (this command's) and a {@code --data-dir} naming the default; the default data
     * directory ({@code defaultData}), which an installed server uses, as it is started with no environment of this
     * command's; and no {@code FORNAX_API_KEY} or {@code FORNAX_KEYS_FILE} in the environment, which would set the
     * server's keys here but couldn't reach the unit. Otherwise the options win over the unit: the server is started
     * by the next route, with them. Refusing instead would make a command that works on one machine fail on another
     * for an installer having run there; and the data directory's lock still keeps it to one server, whichever route
     * started it.
     */
    static boolean plain(Args a, Path data, Path defaultData, UnaryOperator<String> env) {
        for (String o : a.values().keySet())
            if (!o.equals(Detach.WAIT_OPTION) && !o.equals("data-dir")) return false;
        for (String f : a.flags()) if (!f.equals(Detach.FLAG)) return false;
        if (!data.toAbsolutePath().normalize().equals(defaultData.toAbsolutePath().normalize())) return false;
        return blank(env.apply("FORNAX_API_KEY")) && blank(env.apply(Keys.ENV));
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    /**
     * The route for this machine, in the order the class says.
     *
     * @param osName the {@code os.name} system property
     * @param line   this build's compatibility line ({@link #line}), null for none: then no installed unit is looked
     *               for
     * @param plain  whether an installed unit could serve it ({@link #plain})
     * @param forced {@link #ROUTE_PROPERTY}'s value, null when unset
     * @param data   the data directory, which names the transient unit
     */
    static Route choose(String osName, String line, boolean plain, String forced, Path data, Host h) {
        if ("session".equals(forced)) return new Route(Kind.SESSION, null);
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("linux")) {
            if (line != null && plain && unitInstalled(userUnit(line), h))
                return new Route(Kind.USER_UNIT, userUnit(line));
            if (systemdRunAvailable(h)) return new Route(Kind.SYSTEMD_RUN, transientUnit(line, data));
        } else if (os.startsWith("mac")) {
            if (line != null && plain && agentInstalled(agentLabel(line), h))
                return new Route(Kind.LAUNCHD_AGENT, agentLabel(line));
        }
        return new Route(Kind.SESSION, null);
    }

    /**
     * Whether the user unit {@code unit} is installed: {@code systemctl --user show -p LoadState --value} says
     * {@code loaded}. Not {@code systemctl cat}, which reads and prints every file of the unit and says "no files" by
     * its exit code and stderr, where {@code show} asks the manager one property and always exits 0, so its one word
     * decides; {@code not-found}, {@code masked} (the user turned it off) or no manager to ask, are each not installed.
     */
    static boolean unitInstalled(String unit, Host h) {
        Path systemctl = first(SYSTEMCTL, h);
        if (systemctl == null) return false;
        Done d = h.run(List.of(systemctl.toString(), "--user", "show", "-p", "LoadState", "--value", unit));
        return d.code() == 0 && d.out().strip().equals("loaded");
    }

    /** Whether the launchd agent {@code label} is loaded in this user's GUI domain: {@code launchctl print} exits 0. */
    static boolean agentInstalled(String label, Host h) {
        if (!h.isExecutable(LAUNCHCTL)) return false;
        return h.run(List.of(LAUNCHCTL.toString(), "print", "gui/" + h.uid() + "/" + label)).code() == 0;
    }

    /**
     * Whether {@code systemd-run --user} can start the server here: it is installed, at systemd {@link #SYSTEMD_MIN} or
     * later; the user's manager listens ({@code $XDG_RUNTIME_DIR/systemd/private} is a socket); and the user's bus is
     * there, which {@code systemd-run --wait} talks over ({@code DBUS_SESSION_BUS_ADDRESS}, or
     * {@code $XDG_RUNTIME_DIR/bus}). Not {@code systemctl --user is-system-running}: it exits 1 for "degraded", one
     * failed unit anywhere, and for "starting", with the manager working; files are asked first, a process last.
     */
    static boolean systemdRunAvailable(Host h) {
        Path run = first(SYSTEMD_RUN, h);
        String runtime = h.env("XDG_RUNTIME_DIR");
        if (run == null || blank(runtime) || !Path.of(runtime).isAbsolute()) return false;
        if (!h.isSocket(Path.of(runtime, "systemd", "private"))) return false;
        if (blank(h.env("DBUS_SESSION_BUS_ADDRESS")) && !h.isSocket(Path.of(runtime, "bus"))) return false;
        Done v = h.run(List.of(run.toString(), "--version"));
        return v.code() == 0 && systemdVersion(v.out()) >= SYSTEMD_MIN;
    }

    private static final Pattern SYSTEMD_VERSION = Pattern.compile("^systemd (\\d+)");

    /** The version {@code systemd-run --version} gives first ({@code systemd 262 (262.2-1.fc45)}), else 0. */
    static int systemdVersion(String out) {
        Matcher m = SYSTEMD_VERSION.matcher(out.strip());
        try { return m.find() ? Integer.parseInt(m.group(1)) : 0; }
        catch (NumberFormatException e) { return 0; }
    }

    /** The first of {@code paths} that is executable, else null. */
    private static Path first(List<Path> paths, Host h) {
        for (Path p : paths) if (h.isExecutable(p)) return p;
        return null;
    }

    /**
     * The variables systemd sets for each service itself: carried over from a starter that is a service, they would
     * tell the server it is that service (its journal stream, its notify socket, its sockets to listen on).
     */
    static final Set<String> SYSTEMD_OWN = Set.of("INVOCATION_ID", "JOURNAL_STREAM", "NOTIFY_SOCKET",
            "SYSTEMD_EXEC_PID", "MANAGERPID", "MAINPID", "PIDFILE", "CREDENTIALS_DIRECTORY", "RUNTIME_DIRECTORY",
            "STATE_DIRECTORY", "CACHE_DIRECTORY", "LOGS_DIRECTORY", "CONFIGURATION_DIRECTORY", "MEMORY_PRESSURE_WATCH",
            "MEMORY_PRESSURE_WRITE", "FDSTORE", "SERVICE_RESULT", "EXIT_CODE", "EXIT_STATUS");

    /** Their families, by prefix. */
    private static final List<String> SYSTEMD_OWN_PREFIXES = List.of("LISTEN_", "WATCHDOG_", "MONITOR_", "TRIGGER_");

    /** A name systemd takes in an environment assignment. */
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /**
     * The names of {@code env}, the child's environment, to pass on as {@code --setenv=NAME}: each but
     * {@link #SYSTEMD_OWN}, and but one systemd would refuse (a name such as a shell's exported function's, or a value
     * with a control character but tab and newline), which would fail the start where a session of its own takes it.
     * The whole environment, as a session's child inherits it, so the route doesn't change what the server reads (its
     * Hugging Face cache, its natives, a token): systemd starts a unit with its manager's environment, not its
     * starter's.
     */
    static List<String> passedOn(Map<String, String> env) {
        List<String> names = new ArrayList<>();
        for (String name : new TreeSet<>(env.keySet())) {
            if (!ENV_NAME.matcher(name).matches() || SYSTEMD_OWN.contains(name)) continue;
            if (SYSTEMD_OWN_PREFIXES.stream().anyMatch(name::startsWith)) continue;
            if (env.get(name).chars().anyMatch(c -> c < 0x20 && c != '\t' && c != '\n' || c == 0x7f)) continue;
            names.add(name);
        }
        return names;
    }

    /**
     * The names in the user's manager's environment, {@code systemctl --user show-environment}'s {@code out}, that
     * aren't among {@code passed} ({@link #passedOn}): to unset, as systemd starts a unit with its manager's
     * environment under the variables it is given, and the manager's is often a desktop session's, imported whole. A
     * variable this command doesn't have, or has dropped ({@link Detach#CLEARED}), would reach the server from there
     * where a session's child wouldn't have it: a {@code FORNAX_API_KEY} the caller left unset, say. But not
     * {@link #SYSTEMD_OWN}'s, which systemd sets for the service itself, and an unset would take away.
     */
    static List<String> unset(String out, List<String> passed) {
        Set<String> names = new TreeSet<>();
        for (String l : out.lines().toList()) {
            int eq = l.indexOf('=');
            if (eq <= 0) continue;
            String name = l.substring(0, eq);
            if (!ENV_NAME.matcher(name).matches() || passed.contains(name) || SYSTEMD_OWN.contains(name)
                    || SYSTEMD_OWN_PREFIXES.stream().anyMatch(name::startsWith)) continue;
            names.add(name);
        }
        return List.copyOf(names);
    }

    /**
     * {@code systemd-run} for the server's command {@code server} ({@link Detach#serverCommand}), as the transient unit
     * {@code unit}:
     * <ul>
     *   <li>{@code --user}: under the user's manager, in a cgroup of its own;
     *   <li>{@code --wait}, so this process's {@code systemd-run} exits with the server's code if it exits before it
     *       serves, as a session's child does; let go of once it serves ({@link SystemdRunStart#release}), which leaves
     *       the unit running;
     *   <li>{@code --collect}: unloaded once it stops, failed or not, so it leaves nothing for the next start's name
     *       to collide with;
     *   <li>{@code --same-dir}, the working directory a relative path among the options is read against;
     *   <li>{@code UnsetEnvironment=} of {@code unset} ({@link #unset}), the manager's variables the server isn't
     *       given;
     *   <li>{@code --setenv=NAME} for each of {@link #passedOn}, a name alone, which systemd-run takes the value of
     *       from its own environment: no value, {@code FORNAX_API_KEY}'s included, is on any command line. They reach
     *       the manager over the user's own bus, and the unit's settings in {@code $XDG_RUNTIME_DIR/systemd/transient},
     *       which the user alone may read, as the server's {@code /proc/<pid>/environ} already is;
     *   <li>{@code Type=exec}, so a launcher that can't be run fails the start rather than the server;
     *       {@code SuccessExitStatus=143}, a JVM's code after SIGTERM, so {@code systemctl --user stop} isn't a
     *       failure; {@code KillMode=mixed}, so the stop reaches the server alone, which stops its workers as at a
     *       {@code kill}, and only what is left after it is killed;
     *   <li>stdout appended to {@code log}, and stderr to it too ({@code inherit}): systemd opens the file by its name,
     *       as a session's child's JVM does, made 0600 and checked for a link in a folder only this user may change
     *       first ({@link Detach#log}), so it is the same file under the same rules.
     * </ul>
     * Each {@code $} of the command is written {@code $$}: systemd expands {@code $NAME} in a unit's command line, and
     * an option's value with one must reach the server as it was given.
     */
    static List<String> systemdRun(Path systemdRun, String unit, Path log, Path data, List<String> envNames,
            List<String> unset, List<String> server) {
        List<String> cmd = new ArrayList<>(List.of(systemdRun.toString(), "--user", "--wait", "--collect", "--quiet",
                "--same-dir", "--unit=" + unit, "--description=Fornax4j server for " + data
                        + " (fornax server --detach)",
                "-p", "Type=exec", "-p", "SuccessExitStatus=143", "-p", "KillMode=mixed",
                "-p", "StandardOutput=append:" + log, "-p", "StandardError=inherit"));
        if (!unset.isEmpty()) cmd.addAll(List.of("-p", "UnsetEnvironment=" + String.join(" ", unset)));
        for (String n : envNames) cmd.add("--setenv=" + n);
        cmd.add("--");
        for (String s : server) cmd.add(s.replace("$", "$$"));
        return cmd;
    }

    /** {@code systemctl --user start unit}. */
    static List<String> unitStart(Path systemctl, String unit) {
        return List.of(systemctl.toString(), "--user", "start", unit);
    }

    /** {@code launchctl kickstart gui/<uid>/<label>}: starts the agent unless it runs, which it then leaves be. */
    static List<String> kickstart(int uid, String label) {
        return List.of(LAUNCHCTL.toString(), "kickstart", "gui/" + uid + "/" + label);
    }

    /** {@code key=value} lines, as {@code systemctl show} gives them; other lines are skipped. */
    static Map<String, String> properties(String out) {
        Map<String, String> m = new HashMap<>();
        for (String l : out.lines().toList()) {
            int eq = l.indexOf('=');
            if (eq > 0) m.put(l.substring(0, eq).strip(), l.substring(eq + 1).strip());
        }
        return m;
    }

    /** The top-level {@code key = value} lines of {@code launchctl print}, a tab in; a nested section's are deeper. */
    static Map<String, String> launchdProperties(String out) {
        Map<String, String> m = new HashMap<>();
        for (String l : out.lines().toList()) {
            if (!l.startsWith("\t") || l.startsWith("\t\t")) continue;
            int eq = l.indexOf(" = ");
            if (eq > 0) m.putIfAbsent(l.substring(1, eq).strip(), l.substring(eq + 3).strip());
        }
        return m;
    }

    /** Whether {@code /proc/<pid>/cgroup}'s text {@code cgroup} puts the process in the unit {@code unit}. */
    static boolean inUnit(String cgroup, String unit) {
        for (String l : cgroup.lines().toList())
            if (l.endsWith("/" + unit) || l.contains("/" + unit + "/")) return true;
        return false;
    }

    /** How long between looks at the server's discovery file, and at a unit's state. */
    private static final Duration POLL = Duration.ofMillis(200);

    /**
     * A detached server being started, whichever way: what the wait ({@link Detach#start}) asks of it, so the wait and
     * its failures are the same for each route.
     */
    interface Started {
        /** Whether the server discovery names, as {@code pid}, is this start's. */
        boolean isServer(long pid);

        /** Its exit code once it has exited before serving; empty while it is still going. */
        OptionalInt exited();

        /** Waits a moment, or less if it exits. */
        void pause() throws InterruptedException;

        /** Lets go of what this command holds of it (a {@code systemd-run}), leaving the server running. */
        default void release() {}

        /** It, for a message: {@code pid N}, or the unit. */
        String who();

        /** How to stop it, for a message, given its pid when known (0 when not). */
        String stop(long pid);

        /** Where its log is, for a message: {@code its log is <path>}, or how to read it. */
        default String log() { return "its log is " + logName(); }

        /** Its log: the file, or the command that reads it. */
        String logName();

        /** What this start wrote to its log, its last lines, for a failure. */
        String tail();

        /** Whether it joined a unit another start made, so the server is that start's. */
        default boolean joined() { return false; }

        /** Its route's words for the message once it serves: empty for a session, else {@code as <unit>}. */
        default String as() { return ""; }
    }

    /** One started as a session's child: as #1188 had it. */
    static final class SessionStart implements Started {
        private final Process child;
        private final Path log;
        private final long from;

        SessionStart(Process child, Path log, long from) {
            this.child = child;
            this.log = log;
            this.from = from;
        }

        @Override public boolean isServer(long pid) { return pid == child.pid(); }

        @Override public OptionalInt exited() {
            return child.isAlive() ? OptionalInt.empty() : OptionalInt.of(child.exitValue());
        }

        @Override public void pause() throws InterruptedException {
            child.waitFor(POLL.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override public String who() { return "pid " + child.pid(); }

        @Override public String stop(long pid) { return "kill " + child.pid(); }

        @Override public String logName() { return log.toString(); }

        @Override public String tail() { return Detach.tail(log, from, Detach.TAIL_LINES); }
    }

    /**
     * A unit's state, as {@code systemctl --user show} gives it: whether it has stopped and, if so, its main
     * process's code. An unloaded one (collected, or never there) has stopped, its code unknown (-1). One about to
     * restart ({@code auto-restart}) has stopped too: a server that failed once would fail again, and its failure is
     * said now rather than at the end of the wait.
     */
    static OptionalInt unitExit(String unit, Host h) {
        Path systemctl = first(SYSTEMCTL, h);
        if (systemctl == null) return OptionalInt.of(-1);
        Done d = h.run(List.of(systemctl.toString(), "--user", "show", "-p",
                "LoadState,ActiveState,SubState,ExecMainStatus", unit));
        if (d.code() != 0) return OptionalInt.of(-1);
        var p = properties(d.out());
        String active = p.getOrDefault("ActiveState", ""), sub = p.getOrDefault("SubState", "");
        if (!p.getOrDefault("LoadState", "").equals("loaded")) return OptionalInt.of(-1);
        if (!active.equals("inactive") && !active.equals("failed") && !sub.equals("auto-restart"))
            return OptionalInt.empty();
        try { return OptionalInt.of(Integer.parseInt(p.getOrDefault("ExecMainStatus", "-1"))); }
        catch (NumberFormatException e) { return OptionalInt.of(-1); }
    }

    /** Whether {@code unit} is running or starting ({@code active}, {@code activating} or {@code reloading}). */
    static boolean unitRunning(String unit, Host h) {
        Path systemctl = first(SYSTEMCTL, h);
        if (systemctl == null) return false;
        Done d = h.run(List.of(systemctl.toString(), "--user", "show", "-p", "ActiveState", "--value", unit));
        String s = d.out().strip();
        return d.code() == 0 && (s.equals("active") || s.equals("activating") || s.equals("reloading"));
    }

    /**
     * One started through {@code systemd-run --user --wait} ({@link #systemdRun}): {@code systemd-run} is this
     * command's child, and ends with the server's code when the server ends. If it ends while a unit by its name runs,
     * its start was refused for that name, taken by a start meanwhile for the same data directory; this one then
     * joins that unit and waits for its server, which is that start's, with that start's options: once it serves, it
     * is one running already ({@link #joined}), as for a second session's start.
     */
    static final class SystemdRunStart implements Started {
        private final Process systemdRun;
        private final String unit;
        private final Path log;
        private final long from;
        private final Host h;
        private boolean joined;

        SystemdRunStart(Process systemdRun, String unit, Path log, long from, Host h) {
            this.systemdRun = systemdRun;
            this.unit = unit;
            this.log = log;
            this.from = from;
            this.h = h;
        }

        @Override public boolean isServer(long pid) { return inUnit(h.cgroup(pid), unit); }

        @Override public OptionalInt exited() {
            if (joined) return unitExit(unit, h);
            if (systemdRun.isAlive()) return OptionalInt.empty();
            if (unitRunning(unit, h)) {
                joined = true;
                return OptionalInt.empty();
            }
            return OptionalInt.of(systemdRun.exitValue());
        }

        @Override public void pause() throws InterruptedException {
            if (joined) Thread.sleep(POLL.toMillis());
            else systemdRun.waitFor(POLL.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override public void release() { if (systemdRun.isAlive()) systemdRun.destroy(); }

        @Override public String who() { return unit; }

        @Override public String stop(long pid) { return "systemctl --user stop " + unit; }

        @Override public String logName() { return log.toString(); }

        @Override public String tail() { return Detach.tail(log, from, Detach.TAIL_LINES); }

        @Override public String as() { return " as " + unit; }

        /**
         * Joined once {@link #exited} found the unit another's, or once {@code systemd-run} has ended at all, even
         * before {@link #exited} is asked (the wait looks for the server first): with {@code --wait} it runs for as
         * long as the server it started, so a server in the unit with it ended is another start's.
         */
        @Override public boolean joined() { return joined || !systemdRun.isAlive(); }
    }

    /**
     * One started through the installed user unit: its log is where the unit sends it, the user's journal unless it
     * says otherwise, so a failure's tail is the journal's.
     */
    static final class UserUnitStart implements Started {
        private final String unit;
        private final Host h;

        UserUnitStart(String unit, Host h) {
            this.unit = unit;
            this.h = h;
        }

        @Override public boolean isServer(long pid) { return inUnit(h.cgroup(pid), unit); }

        @Override public OptionalInt exited() { return unitExit(unit, h); }

        @Override public void pause() throws InterruptedException { Thread.sleep(POLL.toMillis()); }

        @Override public String who() { return "the user unit " + unit; }

        @Override public String stop(long pid) { return "systemctl --user stop " + unit; }

        @Override public String logName() { return "the unit's, journalctl --user -u " + unit; }

        @Override public String tail() {
            Path journalctl = first(JOURNALCTL, h);
            if (journalctl == null) return "(journalctl --user -u " + unit + ")";
            Done d = h.run(List.of(journalctl.toString(), "--user", "-u", unit, "-n",
                    Integer.toString(Detach.TAIL_LINES), "-o", "cat", "--no-pager"));
            return d.code() == 0 ? d.out().stripTrailing()
                    : "(journalctl --user -u " + unit + ": " + d.out().strip() + ")";
        }

        @Override public String as() { return " as the user unit " + unit; }
    }

    /**
     * One started through the installed launchd agent: launchd says its state, pid, runs and how its last run ended in
     * {@code launchctl print}. A run that has ended counts once the runs have gone past those before the kickstart,
     * so an earlier run's end isn't taken for this one's: while one runs, {@code last exit code} is still the run
     * before's. Its log is the file launchd sends its stderr to, where the server says why it failed, else its
     * stdout's ({@link #agentLog}); null when the agent sets neither, as launchd then sends both to
     * {@code /dev/null}.
     */
    static final class AgentStart implements Started {
        private final String label;
        private final Host h;
        private final long runsBefore;
        private final Path log;
        private final long from;

        /**
         * @param runsBefore the agent's runs before the kickstart ({@link #runs})
         * @param log        its log ({@link #agentLog}), null for none
         * @param from       the log's size before the kickstart, where this start's lines begin
         */
        AgentStart(String label, long runsBefore, Path log, long from, Host h) {
            this.label = label;
            this.runsBefore = runsBefore;
            this.log = log;
            this.from = from;
            this.h = h;
        }

        @Override public boolean isServer(long pid) {
            var s = agentState(label, h);
            return s != null && Long.toString(pid).equals(s.get("pid"));
        }

        @Override public OptionalInt exited() {
            var s = agentState(label, h);
            if (s == null) return OptionalInt.of(-1);   // unloaded meanwhile
            if ("running".equals(s.get("state")) || runs(s) <= runsBefore) return OptionalInt.empty();
            return lastExit(s);
        }

        @Override public void pause() throws InterruptedException { Thread.sleep(POLL.toMillis()); }

        @Override public String who() { return "the launchd agent " + label; }

        @Override public String stop(long pid) {
            return pid > 0 ? "kill " + pid : "launchctl kill TERM gui/" + h.uid() + "/" + label;
        }

        @Override public String log() {
            return log != null ? "its log is " + log : "it keeps no log, as the agent sets no StandardErrorPath or "
                    + "StandardOutPath";
        }

        @Override public String logName() {
            return log != null ? log.toString()
                    : "which the agent doesn't keep (it sets no StandardErrorPath or StandardOutPath)";
        }

        /** Not opened unless a file: a FIFO there would wait for a writer, which the ended run no longer is. */
        @Override public String tail() {
            if (log == null) return "(none)";
            return Files.isRegularFile(log) ? Detach.tail(log, from, Detach.TAIL_LINES) : "(it isn't a file)";
        }

        @Override public String as() { return " as the launchd agent " + label; }
    }

    /**
     * {@code launchctl print}'s top-level properties for {@code label}; null when it isn't loaded, which its code says.
     * Empty when it is, in words not read here, so that a launchctl that words them otherwise waits for the server
     * rather than fails it.
     */
    static Map<String, String> agentState(String label, Host h) {
        Done d = h.run(List.of(LAUNCHCTL.toString(), "print", "gui/" + h.uid() + "/" + label));
        return d.code() == 0 ? launchdProperties(d.out()) : null;
    }

    /** A number at the start: launchd's codes, with or without their meaning after them. */
    private static final Pattern LEADING_INT = Pattern.compile("-?\\d{1,9}");

    /** The signal's number at the end of {@code last terminating signal}'s {@code Killed: 9}. */
    private static final Pattern SIGNAL = Pattern.compile(":\\s*(\\d{1,3})$");

    /**
     * How the agent's last run ended, from {@code state} ({@link #agentState}): its {@code last exit code}, {@code 1}
     * or, with its meaning, {@code 78: EX_CONFIG}; or for a run a signal ended, which launchd gives a
     * {@code last terminating signal = Killed: 9} in place of the code, 128 and the signal's number, as a shell gives
     * it, so a server that crashes before it serves fails the wait at once rather than at its end. Empty for
     * {@code (never exited)}, or for words it doesn't know: not yet.
     */
    static OptionalInt lastExit(Map<String, String> state) {
        Matcher m = LEADING_INT.matcher(state.getOrDefault("last exit code", ""));
        if (m.lookingAt()) return OptionalInt.of(Integer.parseInt(m.group()));
        Matcher sig = SIGNAL.matcher(state.getOrDefault("last terminating signal", ""));
        return sig.find() ? OptionalInt.of(128 + Integer.parseInt(sig.group(1))) : OptionalInt.empty();
    }

    /**
     * The agent's log, from {@code state} ({@link #agentState}): the {@code stderr path} launchd gives, where the
     * server writes what it says, a failure's reason included; else the {@code stdout path}; null for neither, or
     * a path that isn't absolute.
     */
    static Path agentLog(Map<String, String> state) {
        if (state == null) return null;
        for (String key : List.of("stderr path", "stdout path")) {
            String p = state.get(key);
            if (p != null && !p.isBlank() && Path.of(p).isAbsolute()) return Path.of(p);
        }
        return null;
    }

    /** The agent's {@code runs}, 0 when it doesn't say, or isn't loaded ({@code state} null). */
    static long runs(Map<String, String> state) {
        if (state == null) return 0;
        try { return Long.parseLong(state.getOrDefault("runs", "0")); }
        catch (NumberFormatException e) { return 0; }
    }

    /**
     * Starts the server by {@code r}, a route other than a session's ({@link Detach#start} starts that one).
     *
     * @param server the server's command ({@link Detach#serverCommand})
     * @param env    its environment ({@link Detach#environment})
     */
    static Started start(Route r, List<String> server, Map<String, String> env, Path data, Path log, long from, Host h)
            throws IOException {
        switch (r.kind()) {
            case USER_UNIT -> {
                Done d = h.run(unitStart(first(SYSTEMCTL, h), r.name()));
                if (d.code() != 0)
                    throw new Main.Failure("couldn't start the user unit " + r.name() + " (systemctl exited with code "
                            + d.code() + "): " + d.out().strip() + "; journalctl --user -u " + r.name() + " says more");
                return new UserUnitStart(r.name(), h);
            }
            case LAUNCHD_AGENT -> {
                var before = agentState(r.name(), h);
                Path agentLog = agentLog(before);
                long logFrom = 0;   // a log not there yet is begun by this run
                if (agentLog != null) {
                    try { logFrom = Files.size(agentLog); }
                    catch (IOException e) { logFrom = 0; }
                }
                Done d = h.run(kickstart(h.uid(), r.name()));
                if (d.code() != 0)
                    throw new Main.Failure("couldn't start the launchd agent " + r.name() + " (launchctl exited with "
                            + "code " + d.code() + "): " + d.out().strip());
                return new AgentStart(r.name(), runs(before), agentLog, logFrom, h);
            }
            case SYSTEMD_RUN -> {
                List<String> names = passedOn(env);
                // a manager that can't be asked, which systemd-run then can't start a unit with either, unsets none
                Path systemctl = first(SYSTEMCTL, h);
                Done manager = systemctl == null ? new Done(127, "")
                        : h.run(List.of(systemctl.toString(), "--user", "show-environment"));
                var pb = new ProcessBuilder(systemdRun(first(SYSTEMD_RUN, h), r.name(), log, data, names,
                        manager.code() == 0 ? unset(manager.out(), names) : List.of(), server))
                        .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                        // its own words, a refused start's, go in the log the tail of a failure shows
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).redirectErrorStream(true);
                pb.environment().clear();
                pb.environment().putAll(env);   // the values its --setenv=NAME take
                return new SystemdRunStart(h.start(pb), r.name(), log, from, h);
            }
            default -> throw new IllegalArgumentException(r.kind() + " is started by Detach");
        }
    }

    /**
     * The default data directory: the shared server's ({@link org.fornax4j.api.SharedLocations}), which an installed
     * unit's server uses, as it is started with none of this command's environment, and resolves it so itself.
     */
    static Path defaultDataDir() {
        return ServerDiscovery.dataDir(n -> null, System.getProperty("os.name"), org.fornax4j.api.internal.AccountHome::home);
    }

    /** {@link #defaultDataDir}, or null when a shared server's config isn't taken. */
    static Path defaultDataDirOrNull() {
        try { return defaultDataDir(); }
        catch (IllegalStateException e) { return null; }
    }
}
