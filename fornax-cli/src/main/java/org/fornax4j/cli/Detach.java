package org.fornax4j.cli;

import org.fornax4j.NativeLibrary;
import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.SharedLocations;
import org.fornax4j.api.internal.InstallRecord;
import org.fornax4j.api.internal.ServerLock;
import org.fornax4j.api.internal.StrictModes;
import org.fornax4j.cli.Args.UsageException;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * {@code fornax server --detach}: a server that outlives whatever started it (#1188), for an app that starts the
 * shared server when none is running (#939). The command starts itself again, with its options but {@code --detach}
 * and {@code --wait}, as a child that serves; waits until that child's discovery file names it and it attests
 * ({@link ServerDiscovery#find(Path)}), or it exits, or the wait ({@code --wait}, {@link #WAIT} by default) passes;
 * says which, and exits ({@link #start}). The child is started through the {@code fornax} launcher that started this
 * command, when there is one ({@link #LAUNCHER_PROPERTY}), so that it picks its java, jars and JVM options as a
 * {@code fornax server} typed then would; else (a test, or fornax run some other way) as this JVM was started
 * ({@link #command}). It is the server's own rule that it be found or fail ({@code FornaxServer.Builder}'s
 * {@code requireDiscovery}), turned on in the child ({@link #child}), so a host it writes no discovery file for is
 * the child's refusal, in its log, rather than a copy of the server's rule here.
 *
 * <p>How the server leaves its starter is the route {@link DetachRoute} chooses (#1193): the user unit or launchd agent
 * installed for this compatibility line, for a plain {@code fornax server --detach}; else, on Linux,
 * {@code systemd-run --user}; else a session of its own, below. Each route ends in the same wait and the same failures,
 * so an app that starts the shared server has one path to follow.
 *
 * <p>In a session of its own, the child is cut loose from its starter in three ways, on Linux and macOS alike:
 * <ul>
 *   <li>a session of its own: the child calls {@code setsid()} itself through the JDK's foreign function API, first
 *       thing in {@link Main#main} ({@link #ownSession}). A child of {@link ProcessBuilder} is in its parent's process
 *       group but never leads it, so the call can't fail for that, and needs no fork: a JVM can't safely fork itself.
 *       macOS has no {@code setsid} utility, and util-linux's forks when its caller leads a group; one call in the
 *       child is the same code on both, so the tests on Linux run the path macOS takes;
 *   <li>SIGHUP ignored from before the JVM starts, by {@code nohup}, which both have: a JVM started with SIGHUP ignored
 *       keeps it ignored, where one that installs its handlers would run its shutdown hooks on a hangup. Not
 *       {@code -Xrs}, which would leave SIGHUP at its default, ending the process, and take SIGTERM's clean stop too;
 *   <li>stdin from {@code /dev/null}, and stdout and stderr appended to {@value #LOG_NAME} in this machine's folder of
 *       the data directory ({@link ServerDiscovery#hostDir}), beside the discovery file, made owner-only
 *       ({@link #log}), so no terminal or pipe it might outlive is left open.
 * </ul>
 * On Linux, an app's cgroup scope (a desktop app's) still holds such a child, so stopping the scope stops it: hence
 * the systemd routes first, and this one last. Not on Windows yet: it is refused there ({@link #check}).
 */
final class Detach {
    private Detach() {}

    /** The flag. */
    static final String FLAG = "detach";

    /** The server's log, in this machine's folder of the data directory, beside {@value ServerDiscovery#FILE_NAME}. */
    static final String LOG_NAME = "server.log";

    /** The option that sets how long the command waits for the child to serve, in seconds ({@link #WAIT}). */
    static final String WAIT_OPTION = "wait";

    /**
     * The system property the child is started with, so that {@link Main#main} gives it a session of its own and
     * {@code fornax server} requires discovery of it ({@link #init}): a property, not an option, so it is never a
     * command's; cleared as it is read, so it isn't passed on to the server's worker JVMs, which are given its
     * {@code fornax.*} properties.
     */
    static final String CHILD_PROPERTY = "fornax.detached";

    /**
     * The same, as the environment variable a child started through the launcher is given, as the launcher builds the
     * JVM's command line: the launcher turns it into {@link #CHILD_PROPERTY} and unsets it, as a JVM can't unset its
     * own environment, so neither the server nor any process it starts inherits it.
     */
    static final String CHILD_ENV = "FORNAX_DETACHED_CHILD";

    /**
     * The system property the {@code fornax} launcher (bin/fornax) passes its own path in, links followed, for the
     * child to be started through it: its java, jars and {@code JAVA_OPTS} and {@code FORNAX_OPTS} as they are
     * chosen for any {@code fornax}, from the environment the child inherits. Cleared as it is read ({@link #init}).
     */
    static final String LAUNCHER_PROPERTY = "fornax.launcher";

    /**
     * How long the command waits for the child to serve unless {@code --wait} says: long enough for a server to start,
     * its saved pins loaded included. A child still starting then (downloading an {@code -m} model, say) is left to go
     * on, and the command exits {@link #STILL_STARTING}.
     */
    static final Duration WAIT = Duration.ofMinutes(2);

    /**
     * The exit code for a child still starting when the wait ends: not 1, a failure, as it may yet serve, nor 2, a
     * usage mistake's, nor 3, {@link Server#ALREADY_RUNNING}, so that an app can tell it apart and look again.
     */
    static final int STILL_STARTING = 4;

    /**
     * The size past which {@value #LOG_NAME} is set aside, as {@value #LOG_NAME}.1, at a start: a server that runs for
     * weeks, started again and again, would otherwise fill its disk with a log appended to for ever. One old log is
     * kept, the one a failure just before was written to.
     */
    static final long LOG_CAP = 10L * 1024 * 1024;

    /** The launcher's path ({@link #LAUNCHER_PROPERTY}), read at {@link #init}; null when there was none. */
    private static volatile String launcher;

    /** Whether this process is a detached child ({@link #CHILD_PROPERTY}), read at {@link #init}. */
    private static volatile boolean child;

    /** {@link DetachRoute#ROUTE_PROPERTY}'s value, read at {@link #init}; null when unset. */
    private static volatile String route;

    /** {@link DetachRoute#LINE_PROPERTY}'s value, read at {@link #init}; null when unset. */
    private static volatile String line;

    /** How often a busy server is looked for again ({@link #awaitBusy}). */
    private static final Duration POLL = Duration.ofMillis(100);

    /** How many of the log's last lines a failure shows. */
    static final int TAIL_LINES = 20;

    /**
     * The JVM options this command's own JVM is given that the child's needn't repeat: its class path, given again
     * from {@code java.class.path}, which has the launcher's {@code lib/*} expanded.
     */
    private static final Set<String> CLASS_PATH = Set.of("-cp", "-classpath", "--class-path");

    /**
     * The environment variables the child doesn't take, as fornax's tests' child JVMs don't: each adds JVM options
     * meant for one JVM (a debugger's agent and its port, say), which this JVM, still running as the child starts,
     * holds already. Cleared for a child started through the launcher too: the launcher doesn't add them, but the
     * java it runs reads them from its environment, so the child would have them as this JVM does.
     */
    static final List<String> CLEARED = List.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS");

    /** Where {@code nohup} is, on Linux and macOS. */
    private static final List<Path> NOHUP = List.of(Path.of("/usr/bin/nohup"), Path.of("/bin/nohup"));

    /**
     * Refuses {@code --detach} where it can't work: on Windows (not yet), with {@code --exit-on-stdin-eof}, which
     * stops the server when its starter goes, and with {@code --no-discovery}, as nothing could find the server then,
     * nor could this command tell that it serves.
     *
     * @param osName the {@code os.name} system property
     */
    static void check(Args a, String osName) {
        if (a.has("exit-on-stdin-eof"))
            throw new UsageException("--detach and --exit-on-stdin-eof contradict: a detached server outlives whatever "
                    + "started it, and --exit-on-stdin-eof stops it when its starter goes");
        if (a.has("no-discovery"))
            throw new UsageException("--detach needs the discovery file, so leave out --no-discovery: nothing could "
                    + "find a detached server without it");
        if (osName != null && osName.toLowerCase(Locale.ROOT).startsWith("windows"))
            throw new Main.Failure("--detach isn't available on Windows yet; run fornax server without it, or start it "
                    + "as a service");
    }

    /**
     * Reads, and clears, what {@code fornax} was started with for {@code --detach}: the launcher's path, and whether
     * this is a detached child, which it then gives a session of its own ({@link #ownSession}). First thing in
     * {@link Main#main}, before any other thread starts, so that nothing is started outside that session, and the
     * properties never reach a worker JVM.
     */
    static void init() {
        launcher = System.getProperty(LAUNCHER_PROPERTY);
        System.clearProperty(LAUNCHER_PROPERTY);
        child = Boolean.getBoolean(CHILD_PROPERTY);
        System.clearProperty(CHILD_PROPERTY);
        route = System.getProperty(DetachRoute.ROUTE_PROPERTY);
        System.clearProperty(DetachRoute.ROUTE_PROPERTY);
        line = System.getProperty(DetachRoute.LINE_PROPERTY);
        System.clearProperty(DetachRoute.LINE_PROPERTY);
        if (child) ownSession();
    }

    /**
     * Whether this process is a detached child: {@code fornax server} then requires that clients can find it
     * ({@code requireDiscovery}), as its starter waits for its discovery file and nobody else is told its URL.
     */
    static boolean child() { return child; }

    /**
     * {@code --wait}, the seconds to wait for the child to serve, else {@link #WAIT}: a whole number of at least 1,
     * given only with {@code --detach}, whose wait it is.
     */
    static Duration waitOption(Args a) {
        String v = a.option(WAIT_OPTION, null);
        if (v == null) return WAIT;
        if (!a.has(FLAG)) throw new UsageException("--wait is how long --detach waits for the server: give it with "
                + "--detach");
        int seconds;   // an int: 68 years at most, so the deadline's nanoseconds can't overflow
        try { seconds = Integer.parseInt(v.strip()); }
        catch (NumberFormatException e) {
            throw new UsageException("--wait must be a whole number of seconds, not " + v);
        }
        if (seconds < 1) throw new UsageException("--wait must be 1 second or more, not " + v);
        return Duration.ofSeconds(seconds);
    }

    /**
     * Starts the detached server: {@code a} without {@code --detach}, for the data directory {@code dataDir}, which the
     * child is given as {@value ServerDiscovery#DATA_DIR_ENV}; with {@code shared}'s model cache when {@code dataDir}
     * is the shared server's ({@link SharedLocations}), else null and the cache this command's environment says; and
     * {@code note}, a line {@code fornax server} said at start (an older data directory left behind), in its log too,
     * as the child, which finds the new one made, can't tell it; null for none. Called once {@code a} has passed every check a server
     * makes before it binds its port that this process can make, so a mistake is said here, not in the log; what only
     * the server decides (that it can be found, say) the child says, and its log's last lines are shown.
     *
     * @param wait how long to wait for the child to serve ({@link #waitOption})
     * @param out  where the child's URL goes, as {@code fornax server} prints it, then {@code pid N}: the lines a
     *             program reads
     * @param err  where the rest is said, for people
     * @return 0 once the child serves
     * @throws Main.Failure with {@link Server#ALREADY_RUNNING} when a server is running for {@code dataDir} already,
     *                      naming it (one holding the data directory's lock, too busy to answer at once or still
     *                      starting, is waited for, up to {@code wait}, and said as busy or starting if it doesn't
     *                      answer: {@link #awaitBusy}), or the child exits with it; with 1 and the
     *                      log's last lines when it exits otherwise before serving, its code in the message; or with
     *                      {@link #STILL_STARTING} when it is still starting after {@code wait}: one wait, a lock
     *                      holder's included, so a child started once the holder lets go has only what is left of it
     */
    static int start(Args a, Path dataDir, SharedLocations shared, String note, Duration wait, PrintStream out,
            PrintStream err) throws IOException {
        return start(a, dataDir, shared, note, wait, out, err, DetachRoute.Host.REAL);
    }

    /** {@link #start} on the machine {@code h} says. */
    static int start(Args a, Path dataDir, SharedLocations shared, String note, Duration wait, PrintStream out,
            PrintStream err, DetachRoute.Host h) throws IOException {
        Path data = dataDir.toAbsolutePath();
        var running = ServerDiscovery.find(data);
        if (running.isPresent()) throw alreadyRunning(running.get());
        // one wait for both: a busy server's, then the child's
        long deadline = System.nanoTime() + wait.toNanos();
        awaitBusy(data, wait, deadline);
        Path log = log(ServerDiscovery.hostDir(data));

        Path through = launcher(launcher);
        Map<String, String> env = new HashMap<>(System.getenv());
        environment(env, through, data, a.option("api-key", null), shared);
        // the shared server's data directory, which an installed unit serves; unknown (no unit) for a named data
        // directory whose config isn't taken, which this command has said already
        Path sharedData = shared != null ? shared.dataDir() : DetachRoute.defaultDataDirOrNull();
        boolean plain = sharedData != null && DetachRoute.plain(a, data, sharedData, System::getenv);
        var r = DetachRoute.choose(System.getProperty("os.name"), DetachRoute.line(line), plain, route, data, h);
        Files.writeString(log, "[fornax] " + Instant.now().truncatedTo(ChronoUnit.SECONDS) + " fornax server --detach"
                + (r.name() == null ? "" : ", as " + r.name()) + "\n" + (note == null ? "" : "[fornax] " + note + "\n"),
                StandardCharsets.UTF_8, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
        long from = Files.size(log);

        DetachRoute.Started started;
        if (r.kind() == DetachRoute.Kind.SESSION) {
            var pb = new ProcessBuilder(command(a, through))
                    .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).redirectErrorStream(true);
            pb.environment().clear();
            pb.environment().putAll(env);
            started = new DetachRoute.SessionStart(h.start(pb), log, from);
        } else {
            started = DetachRoute.start(r, serverCommand(a, through), env, data, log, from, h);
        }
        return await(started, data, wait, deadline, out, err);
    }

    /**
     * Waits until {@code s}'s server is named by the discovery file and attests, saying so; or it exits before, or
     * {@code wait} passes, failing as {@link #start} says: the one wait every route ends in.
     */
    static int await(DetachRoute.Started s, Path data, Duration wait, PrintStream out, PrintStream err) {
        return await(s, data, wait, System.nanoTime() + wait.toNanos(), out, err);
    }

    /** {@link #await} until {@code deadline}, a {@link System#nanoTime} that {@code wait} began from. */
    static int await(DetachRoute.Started s, Path data, Duration wait, long deadline, PrintStream out,
            PrintStream err) {
        try {
            while (true) {
                var found = ServerDiscovery.find(data);
                if (found.isPresent() && s.isServer(found.get().pid())) {
                    // another start's, with its own options: running already, as a second session's start says
                    if (s.joined()) throw alreadyRunning(found.get());
                    long pid = found.get().pid();
                    err.println("[fornax] serving at " + found.get().openAiBase() + " (pid " + pid + "), detached"
                            + s.as() + "; " + s.log() + "; " + s.stop(pid) + " stops it");
                    out.println(found.get().openAiBase());
                    out.println("pid " + pid);
                    out.flush();
                    return 0;
                }
                var exited = s.exited();
                if (exited.isPresent()) {
                    int code = exited.getAsInt();
                    if (code == Server.ALREADY_RUNNING) {   // another started at the same moment, and holds the lock
                        var other = ServerDiscovery.find(data);
                        if (other.isPresent()) throw alreadyRunning(other.get());
                    }
                    // its code is in the message, and not passed on, but for 3: the codes of this command mean what it
                    // says, and a child's 2 (a usage mistake's) or 4 would mean something else here
                    throw new Main.Failure("the detached server (" + s.who() + ") exited "
                            + (code < 0 ? "" : "with code " + code + " ") + "before serving; the end of its log, "
                            + s.logName() + ":\n" + s.tail(), code == Server.ALREADY_RUNNING ? code : 1);
                }
                if (System.nanoTime() - deadline >= 0)
                    throw new Main.Failure("the detached server (" + s.who() + ") is still starting after "
                            + wait.toSeconds() + " s, and goes on: " + s.log() + "; " + s.stop(0) + " stops it",
                            STILL_STARTING);
                try { s.pause(); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new Main.Failure("interrupted waiting for the detached server (" + s.who() + "); "
                            + s.log());
                }
            }
        } finally {
            s.release();
        }
    }

    /**
     * Waits, until {@code deadline} ({@link System#nanoTime}; {@code wait} is how long it is from the start), while
     * the data directory's lock is held ({@link ServerLock#locked}) by a server that hasn't proved itself:
     * one running too busy to answer in time ({@link ServerLock#busy}: its {@code server.json} names a live process),
     * or one still starting, named by no {@code server.json} yet. A child started then would only wait on the lock and
     * exit 3, having started nothing (#1215). Returns, for a server to be started, once the lock is let go.
     *
     * @throws Main.Failure with {@link Server#ALREADY_RUNNING}, naming it, once it answers; or, saying it is busy or
     *                      starting, when {@code deadline} passes first
     */
    static void awaitBusy(Path data, Duration wait, long deadline) {
        while (true) {
            if (!ServerLock.locked(data)) return;
            var found = ServerDiscovery.find(data);
            if (found.isPresent()) throw alreadyRunning(found.get());
            if (System.nanoTime() - deadline >= 0) {
                var busy = ServerLock.busy(data);
                throw new Main.Failure(busy.isPresent()
                        ? "a Fornax4j server is already running at " + busy.get().url() + " (pid " + busy.get().pid()
                                + "), but is busy: it didn't answer within " + wait.toSeconds() + " s; nothing is "
                                + "started"
                        : "a Fornax4j server is starting: one holds " + ServerLock.file(data) + " but hasn't served "
                                + "within " + wait.toSeconds() + " s; nothing is started", Server.ALREADY_RUNNING);
            }
            try { Thread.sleep(POLL); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Main.Failure("interrupted waiting for the Fornax4j server holding " + ServerLock.file(data));
            }
        }
    }

    /** The failure for a server running for the data directory already: as the server's own refusal says it. */
    private static Main.Failure alreadyRunning(ServerDiscovery.RunningServer s) {
        return new Main.Failure("a Fornax4j server is already running at " + s.url() + " (pid " + s.pid() + ")",
                Server.ALREADY_RUNNING);
    }

    /**
     * The launcher to start the child through: {@code path}, the launcher's {@link #LAUNCHER_PROPERTY}, when it names
     * an executable file; else null, for this JVM's own command line ({@link #command}). One moved or deleted since it
     * started this command (an upgrade, say) is passed over rather than failed on.
     */
    static Path launcher(String path) {
        if (path == null || path.isBlank()) return null;
        Path p = Path.of(path);
        return p.isAbsolute() && Files.isRegularFile(p) && Files.isExecutable(p) ? p : null;
    }

    /**
     * How this {@code fornax} was installed, for the server's {@code GET /v1/info}: the install record's
     * {@code installedBy} ({@code install.sh}) when the record ({@link InstallRecord#recordHomes}, from
     * {@code env} and the account's home, asked of the OS only for a launcher of this run) is taken ({@link InstallRecord#read}) and names this launcher ({@link #LAUNCHER_PROPERTY}, the
     * same file, links followed); else, on Linux, the machine's record ({@link InstallRecord#machineRecord}, under
     * {@link org.fornax4j.api.internal.AccountHome#systemRoot}'s stand-in for {@code /} in Fornax4j's tests), its
     * {@code dnf} or {@code apt}, taken ({@link InstallRecord#readMachine}) and naming this launcher alike (#1462); else
     * null, said as {@code unknown}. A server run some other way (an app's own
     * launcher, a build from source, an app that runs a server itself) is no more the install's for its jars being
     * alike, and a record that names another launcher says nothing about this one.
     */
    static String installedBy(Function<String, String> env, String osName, java.util.function.Supplier<String> userHome) {
        if (launcher(launcher) == null) return null;   // run some other way: the account's home isn't asked for
        try {
            return installedBy(launcher, env, osName, userHome.get(), InstallRecord.machineRecord(osName,
                    org.fornax4j.api.internal.AccountHome.systemRoot()));
        }
        catch (org.fornax4j.api.internal.AccountHome.Unknown e) { return null; }   // unknown, as no record can be read
    }

    /**
     * {@link #installedBy(String, Function, String, String)}, then the machine's record at {@code machineRecord}
     * ({@link InstallRecord#machineRecord}, which a Linux package writes; null for none) when the account's says
     * nothing for this launcher: in the order {@code SharedServer} reads them to start it (#1462).
     */
    static String installedBy(String self, Function<String, String> env, String osName, String userHome,
                              Path machineRecord) {
        String by = installedBy(self, env, osName, userHome);
        if (by != null || machineRecord == null) return by;
        Path me = launcher(self);
        if (me == null || !Files.exists(machineRecord, LinkOption.NOFOLLOW_LINKS)) return null;
        return recordedFor(me, machineRecord, true);
    }

    /** {@link #installedBy(Function, String, String)} for the launcher at {@code self}, which may be null. */
    static String installedBy(String self, Function<String, String> env, String osName, String userHome) {
        Path me = launcher(self);
        if (me == null) return null;
        // the first record there, as SharedServer reads it to start this launcher
        Path home = InstallRecord.recordHomes(env, osName, userHome).stream()
                .filter(h -> Files.exists(h.resolve(InstallRecord.FILE), LinkOption.NOFOLLOW_LINKS)).findFirst().orElse(null);
        return home == null ? null : recordedFor(me, home.resolve(InstallRecord.FILE), false);
    }

    /**
     * The installer the record at {@code file} names when it is taken (the account's, or {@code machine}'s
     * {@link InstallRecord#readMachine}) and names {@code me}, links followed; else null.
     */
    private static String recordedFor(Path me, Path file, boolean machine) {
        try {
            Optional<InstallRecord> r = machine ? InstallRecord.readMachine(file) : InstallRecord.read(file);
            if (r.isEmpty() || r.get().installedBy() == null) return null;
            return Files.isSameFile(me, r.get().launcher()) ? r.get().installedBy() : null;
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException | SecurityException e) {
            return null;   // no record taken, or its launcher is gone: unknown, as the record can't vouch for this one
        }
    }

    /**
     * The child's environment, from this command's {@code env}: {@code data} as {@value ServerDiscovery#DATA_DIR_ENV},
     * {@code key} as {@code FORNAX_API_KEY} (in the environment, never on a command line others can read), and,
     * started through the launcher {@code throughLauncher} (null for none), {@link #CHILD_ENV}. For a server of its
     * own data directory ({@code shared} null), the rest as it is, so the launcher reads the same {@code FORNAX_JAVA}, {@code FORNAX_CLI_LIB},
     * {@code JAVA_OPTS} and {@code FORNAX_OPTS} this command's did, but {@link #CLEARED}. For the shared server, only
     * the allowlist passes, with its model cache and model folders, and on Linux and macOS the account's home as
     * {@code HOME} ({@link SharedLocations#serverEnvironment}), as an
     * app's start gives it, so it runs and keeps its data as the
     * account's install says, whoever starts it; but for this command's own {@code FORNAX_API_KEY} and
     * {@code FORNAX_KEYS_FILE}, which are this server's options, given here, and which the server would otherwise
     * start without.
     */
    static void environment(Map<String, String> env, Path throughLauncher, Path data, String key,
            SharedLocations shared) {
        env.keySet().removeAll(CLEARED);
        if (shared != null) {
            String apiKey = env.get("FORNAX_API_KEY"), keys = env.get(Keys.ENV);
            shared.serverEnvironment(env, throughLauncher);
            if (apiKey != null) env.put("FORNAX_API_KEY", apiKey);
            if (keys != null) env.put(Keys.ENV, keys);
        }
        env.remove(CHILD_ENV);
        env.put(ServerDiscovery.DATA_DIR_ENV, data.toString());
        if (key != null) env.put("FORNAX_API_KEY", key);
        if (throughLauncher != null) env.put(CHILD_ENV, "1");
    }

    /**
     * The child's command in a session of its own: {@code nohup}, then the server's command ({@link #serverCommand}).
     */
    static List<String> command(Args a, Path launcher) {
        Path nohup = NOHUP.stream().filter(Files::isExecutable).findFirst()
                .orElseThrow(() -> new Main.Failure("--detach needs nohup, at /usr/bin/nohup or /bin/nohup"));
        List<String> cmd = new ArrayList<>(List.of(nohup.toString()));
        cmd.addAll(serverCommand(a, launcher));
        return cmd;
    }

    /**
     * The server's command, on any route but an installed unit's: {@code launcher} when there is one
     * ({@link #launcher}); else this JVM's java with its JVM options ({@link #jvmOptions}), its natives
     * ({@link #nativesOption}) and {@link #CHILD_PROPERTY}, its class path and main class; then {@code server} with
     * {@code a}'s options ({@link #serverArgs}).
     */
    static List<String> serverCommand(Args a, Path launcher) {
        List<String> argv = ProcessHandle.current().info().arguments().map(Arrays::asList).orElse(List.of());
        return serverCommand(a, launcher, Path.of(System.getProperty("java.home"), "bin", "java"), argv,
                System.getProperty("java.class.path"), NativeLibrary.searchDirs());
    }

    /**
     * {@link #serverCommand(Args, Path)} for a JVM whose java is {@code java}, whose command line without the java
     * executable is {@code argv}, whose class path is {@code classPath}, and whose native library folders are
     * {@code natives} ({@link NativeLibrary#searchDirs}).
     */
    static List<String> serverCommand(Args a, Path launcher, Path java, List<String> argv, String classPath,
            List<String> natives) {
        if (launcher != null) {
            List<String> cmd = new ArrayList<>(List.of(launcher.toString()));
            cmd.addAll(serverArgs(a));
            return cmd;
        }
        List<String> cmd = new ArrayList<>(List.of(java.toString()));
        for (String o : jvmOptions(argv, Main.class.getName()))
            if (!o.startsWith(LIBRARY_PATH_OPTION)) cmd.add(o);   // given again, whole, below
        String n = nativesOption(natives);
        if (n != null) cmd.add(n);
        cmd.add("-D" + CHILD_PROPERTY + "=true");
        cmd.addAll(List.of("-cp", classPath, Main.class.getName()));
        cmd.addAll(serverArgs(a));
        return cmd;
    }

    /** The JVM option that names the native library folders, {@code fornax.library.path}, up to its value. */
    static final String LIBRARY_PATH_OPTION = "-Dfornax.library.path=";

    /**
     * The JVM option that gives a server started without a launcher the natives this command runs on (#1404):
     * {@code -Dfornax.library.path=} the folders {@code natives}, this JVM's {@code fornax.library.path} then its
     * {@code FORNAX_LIBRARY_PATH}, in that order; null when there are none, for a natives jar on the class path. An
     * install that keeps its natives as a folder, not a natives jar (Fornax4j Studio's bundled Fornax4j), names it to a
     * launcher of a version from before {@link #LAUNCHER_PROPERTY} as {@code FORNAX_LIBRARY_PATH}, which the shared
     * server's environment never takes from its caller ({@link SharedLocations#serverEnvironment}): on the command
     * line, as its java, jars and JVM options are, the server starts on that install's natives, whoever starts it.
     */
    static String nativesOption(List<String> natives) {
        return natives.isEmpty() ? null : LIBRARY_PATH_OPTION + String.join(File.pathSeparator, natives);
    }

    /**
     * The JVM options in {@code argv}, this JVM's own command line without the java executable: everything before the
     * main class, but the class path ({@link #CLASS_PATH}). The launcher's {@code FORNAX_OPTS} and {@code JAVA_OPTS}
     * are among them. Where the main class isn't on the line (started with {@code -jar}, or an argument file, or a
     * system that won't say), only the native access every fornax command runs with.
     */
    static List<String> jvmOptions(List<String> argv, String mainClass) {
        int main = argv.indexOf(mainClass);
        if (main < 0) return List.of("--enable-native-access=ALL-UNNAMED");
        List<String> options = new ArrayList<>();
        for (int i = 0; i < main; i++) {
            String o = argv.get(i);
            if (CLASS_PATH.contains(o)) i++;
            else if (!o.startsWith("--class-path=")) options.add(o);
        }
        return options;
    }

    /**
     * {@code server}, then {@code a}'s options as {@code --name=value} and flags, but {@code --detach} and
     * {@code --wait}, this command's, and {@code --api-key} and {@code --data-dir}, which go in the environment.
     */
    static List<String> serverArgs(Args a) {
        List<String> args = new ArrayList<>(List.of("server"));
        for (String name : new TreeSet<>(a.values().keySet())) {
            if (name.equals("api-key") || name.equals("data-dir") || name.equals(WAIT_OPTION)) continue;
            for (String v : a.all(name)) args.add("--" + name + "=" + v);
        }
        for (String f : new TreeSet<>(a.flags()))
            if (!f.equals(FLAG)) args.add("--" + f);
        return args;
    }

    /** {@code rw-------}. */
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    /**
     * The log in {@code hostDir}, made if need be, with the folders to it 0700 as the server makes them, and the file
     * 0600 from the moment it exists, as the discovery file is: a server's log names its models and its clients'
     * requests. One there already is kept, appended to, and made 0600 if it wasn't; but one over {@link #LOG_CAP} is
     * renamed to {@value #LOG_NAME}.1 first, in place of the one there (a rename, which moves the name, never what a
     * link points to), made 0600 too, and a new one begun; unless a server holds the data directory's lock
     * ({@link ServerLock#held}): one still starting, with no discovery file yet, writes to it, and would write on into
     * the renamed file, which the next rename deletes. A link, or anything but a file, is refused, as a link could
     * point the log anywhere. A folder anyone else could change is refused first, as the server refuses it for its
     * discovery file ({@link StrictModes#ownFolder}): the child opens the log by its name, so whoever else could write
     * the folder could swap a link in after this check, to have the server's output appended to any file of this
     * user's; in a folder only this user can change, the names checked here are the files opened.
     */
    static Path log(Path hostDir) throws IOException {
        Files.createDirectories(hostDir,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            StrictModes.ownFolder(hostDir, StrictModes.processUid(), "a log");
        } catch (IllegalArgumentException e) {
            throw new Main.Failure("the server's folder " + hostDir + " " + e.getMessage()
                    + "; --detach writes the server's log there");
        }
        Path log = hostDir.resolve(LOG_NAME);
        if (Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS)
                && Files.readAttributes(log, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS).size() > LOG_CAP
                && !ServerLock.held(hostDir.resolve(ServerLock.NAME))) {
            Path old = hostDir.resolve(LOG_NAME + ".1");
            try {
                Files.move(log, old, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {   // a folder there by that name, say
                throw new Main.Failure("couldn't set " + log + " aside as " + old + " (" + e.getMessage()
                        + "): move one or both away to start a detached server");
            }
            ownerOnly(old);
        }
        try {
            Files.createFile(log, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        } catch (FileAlreadyExistsException e) {
            if (!Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS))
                throw new Main.Failure(log + " is there, and isn't a file: move it away to start a detached server");
            ownerOnly(log);
        }
        return log;
    }

    /** Makes the file {@code f} 0600 if it isn't, without following a link. */
    private static void ownerOnly(Path f) throws IOException {
        var view = Files.getFileAttributeView(f, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (!view.readAttributes().permissions().equals(OWNER_ONLY)) view.setPermissions(OWNER_ONLY);
    }

    /**
     * The last {@code lines} lines of {@code log} from the byte {@code from} on: what this start wrote. A log shorter
     * than {@code from}, cut or rotated since, is read from its start, as all of it is then this start's.
     */
    static String tail(Path log, long from, int lines) {
        try (var f = new RandomAccessFile(log.toFile(), "r")) {
            long begin = from > f.length() ? 0 : from;
            long start = Math.max(begin, f.length() - 64 * 1024);   // enough for the lines, without reading a long log
            byte[] b = new byte[(int) Math.max(0, f.length() - start)];
            f.seek(start);
            f.readFully(b);
            List<String> all = new String(b, StandardCharsets.UTF_8).lines().toList();
            return String.join("\n", all.subList(Math.max(0, all.size() - lines), all.size()));
        } catch (IOException e) {
            return "(can't read it: " + e.getMessage() + ")";
        }
    }

    /**
     * Gives this process, the detached child, a session of its own, through C's {@code setsid()}: no terminal's
     * hangup or job control reaches it, nor a signal to its starter's process group. Exits with 1, saying why in the
     * log, if it can't, rather than serve tied to its starter. One that leads its session already is left as it is: a
     * unit's or a launchd agent's main process, which its manager started in a session of its own, and which
     * {@code setsid()} would fail for (a session's leader can't start another).
     */
    static void ownSession() {
        int sid;
        try {
            var linker = Linker.nativeLinker();
            var getsid = linker.downcallHandle(linker.defaultLookup().find("getsid").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            if ((int) getsid.invokeExact(0) == ProcessHandle.current().pid()) return;
            var handle = linker.downcallHandle(linker.defaultLookup().find("setsid").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT));
            sid = (int) handle.invokeExact();
        } catch (Throwable t) {
            System.err.println("fornax server: couldn't start a session of its own for --detach: " + t);
            System.exit(1);
            return;
        }
        if (sid < 0) {
            System.err.println("fornax server: couldn't start a session of its own for --detach (setsid failed)");
            System.exit(1);
        }
    }
}
