package org.fornax4j.api;

import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.SharedServerException.IncompatibleServer;
import org.fornax4j.api.SharedServerException.InstallMoved;
import org.fornax4j.api.SharedServerException.NotInstalled;
import org.fornax4j.api.SharedServerException.NotRunning;
import org.fornax4j.api.SharedServerException.ServerBusy;
import org.fornax4j.api.SharedServerException.ServerStartFailed;
import org.fornax4j.api.SharedServerException.StartTimedOut;
import org.fornax4j.api.internal.AccountHome;
import org.fornax4j.api.internal.Clients;
import org.fornax4j.api.internal.InstallRecord;
import org.fornax4j.api.internal.Json;
import org.fornax4j.api.internal.ServerLock;
import org.fornax4j.api.internal.StrictModes;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Joins the Fornax4j Server this user's apps share on this machine, starting it when none is running (#939), so that
 * each model is loaded once for every app rather than once in each:
 *
 * <pre>{@code
 * RunningServer server = SharedServer.connect();   // found, or started and waited for
 * URI openAi = server.openAiBase();                // for any OpenAI client, with server.token() as its key
 * }</pre>
 *
 * or {@link Fornax#shared()}, a {@link Fornax} on it. How it goes:
 * <ol>
 *   <li>The running server for the data directory ({@link ServerDiscovery#find(Path)}: its {@code server.json}, and
 *       its proof that it holds the token), if there is one; its version is then checked
 *       ({@link Options.Builder#versions}). The data directory is {@link Options.Builder#dataDir}'s, else
 *       {@value ServerDiscovery#DATA_DIR_ENV}'s, else the shared server's ({@link SharedLocations}: the machine's
 *       config, the user's, or the platform's place under the account's home), which no other variable of this app's
 *       environment moves, so every app finds the same server. While the data directory's lock is held by a server
 *       that hasn't proved itself (one running, too busy to answer in time, loading a model, say; or one still
 *       starting), it is looked for again until it answers, up to {@link Options.Builder#timeout}, and never sent its
 *       token until it has proved itself; nothing is started meanwhile, as a second server would only wait on the
 *       lock, then exit. One that doesn't answer in time is a {@link SharedServerException.ServerBusy} when its
 *       {@code server.json} names a live process, else a {@link SharedServerException.StartTimedOut}.
 *   <li>If there is none, and {@link Options.Builder#start} allows, a launcher: {@value #SERVER_COMMAND_ENV} (an
 *       override, for tests and operators), else the one Fornax4j's installer recorded in its install record
 *       ({@code install.json} under the account's home), else the one it put in place ({@link #installPaths}), else
 *       the one the machine's record names, which a Linux package writes for all users ({@link #systemRecord}), else
 *       {@link Options.Builder#serverCommand}, an app's own bundled one, for a machine where Fornax4j isn't installed.
 *       Never one found on {@code PATH}: a {@code fornax} there may be another program of that name, which would be
 *       run with the user's environment. An app that bundles a launcher may have an installed one too old for it
 *       passed over for its own ({@link Options.Builder#olderInstall}).
 *   <li>{@code <launcher> server --detach --wait <seconds left> --data-dir <the data directory>}, the shared
 *       server's too, so a launcher from before {@link SharedLocations} starts it where this app looks for it.
 *       {@code --detach} chooses how the server leaves this process (a
 *       systemd user unit, {@code systemd-run --user}, a launchd agent, or a session of its own), waits until it
 *       serves, and says how it went by its exit code. For the shared server's data directory the launcher is given
 *       only an allowlist of this app's environment, with the shared server's model cache as {@code HF_HOME} and,
 *       on Linux and macOS, the account's home as {@code HOME} ({@link SharedLocations#serverEnvironment}), so the server reads the account's models and runs as the
 *       account's install says, never as this app's environment would have it; what that environment names that the
 *       server ignores is logged once, as a warning. The server it starts is then found again, as in 1, rather than
 *       taken from what the command printed, and its version checked.
 * </ol>
 * A server started here is detached: it keeps running after this app quits, so the next app joins it rather than
 * start another. It has no idle exit; its idle models unload as any server's do, and {@link #stop()} ends it, as
 * {@code fornax server stop} does, and fornax-studio-server's {@code POST /api/server/stop}, for Fornax4j Studio. Two
 * apps that start one at once end up on one: the second server exits as already
 * running, and its app joins the first. So do two threads of one app: {@link #connect} may be called from any thread,
 * and calls at once each run a launcher, with no lock in this process, as the server's own lock on the data directory
 * already settles which one serves, across apps as within one; each such call costs a launcher's start.
 *
 * <p>Any app may stop or restart the shared server, and a restarted one has a new token, and may have a new port: a
 * {@link RunningServer} from {@link #connect} names the server as it was, and is refused (a 401) or can't connect once
 * it has gone, so an app on its own client calls {@link #connect} again then. {@link Fornax#shared()} does that
 * itself: it joins again, with the same options, when a request finds the server gone, sends again only a request
 * that no server acted on, and tells {@link Options.Builder#onRejoin} of each server joined so.
 *
 * <p>An app that has to keep its own server (its own data directory, models or keys) starts one itself, with
 * {@code --no-discovery}, and doesn't call this. Starting one isn't available on Windows yet: there, a server already
 * running is joined, and with none {@link #connect} throws an {@link UnsupportedOperationException}.
 */
public final class SharedServer {
    private SharedServer() {}

    /**
     * The environment variable that names the launcher to start the server with, in place of an installed one and of
     * {@link Options.Builder#serverCommand}: an override for tests and operators, a full path to an executable
     * {@code fornax} (or a launcher of the same command line).
     */
    public static final String SERVER_COMMAND_ENV = "FORNAX_SERVER_COMMAND";

    /** How long {@link #connect} waits for a server to start, unless {@link Options.Builder#timeout} says: 30 s. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    /** The longest timeout taken: a day. Longer is a slip more often than a wish. */
    static final Duration MAX_TIMEOUT = Duration.ofDays(1);

    /**
     * How long past the timeout the launcher is given to exit: it waits {@code --wait} seconds itself, counted once its
     * JVM has started, then says so and exits 4, which says more than a launcher killed here would.
     */
    static final Duration EXIT_GRACE = Duration.ofSeconds(10);

    /** The longest {@code GET /v1/info} is waited for: the server is there, and answers it at once. */
    static final Duration INFO_TIMEOUT = Duration.ofSeconds(5);

    /** How often the data directory is looked at again, waiting for the server another start won the race with. */
    static final Duration POLL = Duration.ofMillis(100);

    /** How many of the launcher's last stderr lines a failure carries: as many as {@code --detach} shows of its log. */
    static final int TAIL_LINES = 20;

    /** The most of the launcher's output kept, its end: far more than {@link #TAIL_LINES} take. */
    static final int MAX_OUTPUT = 64 << 10;

    /**
     * The environment variables the launcher isn't given. The JVM option ones, as {@code --detach} clears them for its
     * server too: each holds options for one JVM (a debugger's agent and its port), which this app's JVM has already.
     * And the API key settings, which this app's {@link FornaxConfig} may read: the shared server is for every app of
     * the user's, each of which reaches it with the discovery file's token, so it is started with no key of one app's.
     */
    static final List<String> CLEARED = List.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS",
            "FORNAX_API_KEY", "FORNAX_KEYS_FILE");

    /** {@code fornax server --detach}'s exit codes, as {@code fornax server} documents them. */
    static final int SERVING = 0, FAILED = 1, USAGE = 2, ALREADY_RUNNING = 3, STILL_STARTING = 4;

    /** {@link #stop(Options)} with the defaults: {@link Options#defaults()}, the shared server's data directory. */
    public static StopResult stop() { return stop(Options.defaults()); }

    /**
     * Stops the server of {@code options}' data directory ({@link Options.Builder#dataDir}, else
     * {@value ServerDiscovery#DATA_DIR_ENV}'s, else the shared server's, as {@link #connect} finds it), and waits for it
     * to be gone, up to {@link Options.Builder#timeout} (at least 5 seconds for the wait itself); its other options
     * aren't read. Every app joined to it loses its models, and {@link Fornax#shared()} joins again, starting a server,
     * only at its next request. How it goes:
     * <ol>
     *   <li>The server is found as {@link #connect} finds it: its {@code server.json}, the user's alone, and its proof
     *       that it holds the file's token ({@link ServerDiscovery#find(Path)}); one holding the data directory's lock
     *       that hasn't proved itself yet (busy, or starting) is waited for, as connect waits. A {@code server.json}
     *       whose server doesn't prove itself is not running.
     *   <li>It is asked to stop itself: {@code POST /v1/shutdown} with the token from its {@code server.json}, the one
     *       credential the server takes for that (not an API key). It answers 202, then closes as at Ctrl-C: its
     *       {@code server.json} deleted, its models unloaded (waiting for a load or call under way up to its
     *       {@code --shutdown-seconds}), and {@code fornax server} exits 0. Nothing is signalled, and no service manager
     *       is asked: an installed login service sees a clean exit.
     *   <li>It waits until the {@code server.json} no longer names that server and it no longer proves itself at
     *       {@code /health}.
     * </ol>
     *
     * @return what was done, never null: {@link StopResult.Outcome#STOPPED}, {@link StopResult.Outcome#NOT_RUNNING},
     *         {@link StopResult.Outcome#PREDATES_STOP} for a server from before {@code POST /v1/shutdown}, which
     *         answers 404, with its version and pid to stop it by {@code kill}, or
     *         {@link StopResult.Outcome#COULD_NOT_STOP} with the reason (a server too busy to prove itself, a refusal,
     *         one still there at the end of the wait, a config that isn't taken), each with words for a person
     */
    public static StopResult stop(Options options) {
        return SharedServerStop.stop(Objects.requireNonNull(options, "options"), Environment.current());
    }

    /**
     * {@link #stop(Options)}, stopping as {@code how} says: {@link Stop#now()} as {@code stop(options)} does, or
     * {@link Stop#whenIdle(Duration)}, once the server's work under way has ended (#1449). For that, the server is
     * asked first whether it can ({@code GET /health}'s {@code "stop_when_idle": true}); one from before it, which
     * would ignore the ask and stop at once, isn't asked to stop, and the result is
     * {@link StopResult.Outcome#CANNOT_STOP_WHEN_IDLE} with its version, so an app can offer to stop it now instead.
     * One that can is asked ({@code POST /v1/shutdown} with {@code {"when": "idle", "deadline": ...}}): it takes no new
     * work from then on (a request for any is refused, {@code 503 server_stopping}), and stops once nothing is under
     * way, or at the deadline. This returns once it has gone, waiting up to the deadline and then
     * {@link Options.Builder#timeout} (at least 5 seconds) more, for its close; or when another app cancels the stop
     * ({@code DELETE /v1/shutdown}), which is {@link StopResult.Outcome#COULD_NOT_STOP}, saying so. While it waits,
     * the server's {@code GET /health} says what it waits for, in {@code stopping}.
     *
     * @return what was done, never null, as {@link #stop(Options)} says, or {@code CANNOT_STOP_WHEN_IDLE}
     */
    public static StopResult stop(Options options, Stop how) {
        return SharedServerStop.stop(Objects.requireNonNull(options, "options"), Objects.requireNonNull(how, "how"),
                Environment.current());
    }

    /** How {@link #stop(Options, Stop)} stops the server: at once, or once it is idle. Immutable. */
    public static final class Stop {
        /** The longest deadline {@link #whenIdle} takes: a week. */
        public static final Duration MAX_DEADLINE = Duration.ofDays(7);

        private static final Stop NOW = new Stop(null);

        private final Duration deadline;

        private Stop(Duration deadline) { this.deadline = deadline; }

        /**
         * At once, as {@link #stop(Options)} does: the server waits for a load or call under way up to its
         * {@code --shutdown-seconds}.
         */
        public static Stop now() { return NOW; }

        /**
         * Once nothing is under way on the server (no call, load, download or clip, of any app's), or {@code deadline}
         * from now, whichever comes first; at the deadline it stops as {@link #now()} does.
         *
         * @throws IllegalArgumentException for a deadline that isn't after now, or is past {@link #MAX_DEADLINE}
         */
        public static Stop whenIdle(Duration deadline) {
            Objects.requireNonNull(deadline, "deadline");
            if (deadline.isNegative() || deadline.isZero() || deadline.compareTo(MAX_DEADLINE) > 0)
                throw new IllegalArgumentException("a stop's deadline is more than 0 and at most "
                        + MAX_DEADLINE.toDays() + " days, not " + deadline);
            return new Stop(deadline);
        }

        /** How long from the ask the server waits for idle, at most; null for {@link #now()}. */
        public Duration deadline() { return deadline; }

        @Override public String toString() {
            return deadline == null ? "Stop.now()" : "Stop.whenIdle(" + deadline + ")";
        }
    }

    /**
     * What {@link #stop} did.
     *
     * @param outcome stopped, not running, or not stopped, and why in kind ({@link Outcome})
     * @param pid     the server's process id, as its {@code server.json} names it, once the server proved itself; 0 when
     *                none proved itself
     * @param reason  what was done, or why not, in words for a person: never null, and never the token
     * @param version the server's version, as its {@code server.json} says it, once the server proved itself; null when
     *                none proved itself
     */
    public record StopResult(Outcome outcome, long pid, String reason, String version) {
        public StopResult {
            Objects.requireNonNull(outcome, "outcome");
            Objects.requireNonNull(reason, "reason");
        }

        /** A result with no version: as before {@link #version} was added. */
        public StopResult(Outcome outcome, long pid, String reason) { this(outcome, pid, reason, null); }

        /** What {@link SharedServer#stop} did. */
        public enum Outcome {
            /** It was running, and has stopped. */
            STOPPED,
            /** None was running for the data directory, so nothing was done. */
            NOT_RUNNING,
            /** It wasn't stopped, or hadn't ended by the end of the wait; {@link StopResult#reason()} says why. */
            COULD_NOT_STOP,
            /**
             * Asked to stop when idle ({@link Stop#whenIdle}), the server is one from before that, which would stop
             * at once: it wasn't asked, and runs on. {@link StopResult#version()} says its version.
             */
            CANNOT_STOP_WHEN_IDLE,
            /**
             * The server predates stopping ({@code POST /v1/shutdown} answered 404): it wasn't stopped, and runs on.
             * {@link StopResult#pid()} and {@link StopResult#version()} name it, for the person to stop it by its
             * pid ({@code kill}), or to update Fornax4j. Before 0.4.15 this was {@link #COULD_NOT_STOP}, told by its
             * {@link StopResult#reason()} alone.
             */
            PREDATES_STOP
        }

        /** Whether no server runs now that {@link SharedServer#stop} has returned: stopped, or none running. */
        public boolean gone() { return outcome == Outcome.STOPPED || outcome == Outcome.NOT_RUNNING; }
    }

    /** {@link #connect(Options)} with the defaults: {@link Options#defaults()}. */
    public static RunningServer connect() { return connect(Options.defaults()); }

    /**
     * The shared server, found or started as above, and checked to be of a version {@code options} takes. Where the
     * options name the app ({@link Options.Builder#client}), it is then registered with the server
     * ({@code POST /v1/clients}, F4J-001 Rule 5.1), best effort: a failure is logged, and never fails the connect.
     *
     * @throws SharedServerException.NotRunning         when none runs and {@code start(false)} says not to start one
     * @throws SharedServerException.NotInstalled       when none runs and no launcher is found, saying where it looked
     * @throws SharedServerException.IncompatibleServer for a server of a version outside the range, which is left
     *                                                  running
     * @throws SharedServerException.ServerStartFailed  when the launcher failed to start one, with its exit code and
     *                                                  the end of what it said
     * @throws SharedServerException.StartTimedOut      when none serves within the timeout; one still starting goes on
     * @throws SharedServerException.ServerBusy         when one is running, but too busy to prove itself within the
     *                                                  timeout; it is left running, and nothing is started
     * @throws SharedServerException                    for a server that wouldn't say its version, or a wait that was
     *                                                  interrupted (the thread's interrupt status is set again; a
     *                                                  launcher it started goes on, so the server it starts is the
     *                                                  next caller's)
     * @throws UnsupportedOperationException            on Windows, when none runs: starting one isn't available there
     *                                                  yet
     * @throws IllegalStateException                    for a shared server's config that isn't taken (malformed, or one
     *                                                  someone else could change), naming it and saying why
     *                                                  ({@link SharedLocations})
     */
    public static RunningServer connect(Options options) {
        return connect(Objects.requireNonNull(options, "options"), Environment.current());
    }

    /**
     * What {@link #connect} reads of the machine: the environment, the OS's name, the account's home and the machine's
     * config folder, given apart so that tests can say what a launcher's lookup sees, and that the launcher is given
     * the same environment. The home and the config folder are looked up when first asked for: an app that names its
     * data directory and its launcher never asks the OS for them.
     */
    static final class Environment {
        private final Map<String, String> variables;
        private final String osName;
        private final Supplier<String> home;
        private final Supplier<Path> machineConfig;
        private final Path systemRecord;

        /** @param systemRecord where the machine's install record is looked for ({@link SharedServer#systemRecord}), or null for none */
        Environment(Map<String, String> variables, String osName, Supplier<String> home, Supplier<Path> machineConfig,
                    Path systemRecord) {
            this.variables = Map.copyOf(variables);
            this.osName = osName;
            this.home = once(home);
            this.machineConfig = once(machineConfig);
            this.systemRecord = systemRecord;
        }

        /** A machine with no install record for all users ({@link #systemRecord}). */
        Environment(Map<String, String> variables, String osName, Supplier<String> home, Supplier<Path> machineConfig) {
            this(variables, osName, home, machineConfig, null);
        }

        Environment(Map<String, String> variables, String osName, String home, Path machineConfig) {
            this(variables, osName, () -> home, () -> machineConfig);
        }

        /** The machine's config in its place ({@link SharedLocations#machineConfigDir}), asked of the OS on Windows. */
        Environment(Map<String, String> variables, String osName, String home) {
            this(variables, osName, () -> home, () -> SharedLocations.machineConfigDir(osName));
        }

        /** This process's: its environment, and the account's home from the OS ({@link AccountHome}), not {@code user.home}. */
        static Environment current() {
            String os = System.getProperty("os.name");
            return new Environment(System.getenv(), os, AccountHome::home, () -> SharedLocations.machineConfigDir(os),
                    SharedServer.systemRecord(os, AccountHome.systemRoot()));
        }

        Map<String, String> variables() { return variables; }

        String osName() { return osName; }

        /** @throws AccountHome.Unknown when the OS can't give it */
        String home() { return home.get(); }

        Path machineConfig() { return machineConfig.get(); }

        /** Where the machine's install record is looked for ({@link SharedServer#systemRecord}); null for none. */
        Path systemRecord() { return systemRecord; }

        /** The shared server's locations on this machine, for this account ({@link SharedLocations#resolve}). */
        SharedLocations locations() {
            return SharedLocations.resolve(machineConfig(), SharedLocations.userConfigDir(osName, home()), osName, home());
        }

        /** {@code s}'s value, asked for once, when first wanted. */
        private static <T> Supplier<T> once(Supplier<T> s) {
            return new Supplier<>() {
                private T value;
                @Override public synchronized T get() {
                    if (value == null) value = s.get();
                    return value;
                }
            };
        }

        /** The variable {@code name}, or null when it is unset or blank. */
        String get(String name) {
            String v = variables.get(name);
            return v == null || v.isBlank() ? null : v.strip();
        }
    }

    /**
     * The data directory {@code o} names, else {@value ServerDiscovery#DATA_DIR_ENV}, else the shared server's on the
     * machine {@code env} says ({@link SharedLocations}), made absolute: as {@link ServerDiscovery#dataDir()} has it.
     */
    static Path dataDir(Options o, Environment env) {
        if (o.dataDir() != null) return o.dataDir().toAbsolutePath();
        String named = env.get(ServerDiscovery.DATA_DIR_ENV);
        return (named != null ? Path.of(named) : env.locations().dataDir()).toAbsolutePath();
    }

    /**
     * The server the discovery file of {@code o}'s data directory names now, without the stale check
     * ({@link ServerDiscovery#read}: bounded at 2 seconds, and empty for no file or one it refuses): how
     * {@link Fornax#shared} tells a server that holds work, doesn't answer, and whose process lives, gone (the file
     * names another run) from busy. Never asks a server anything, and never starts one.
     */
    static Optional<RunningServer> listed(Options o) {
        return ServerDiscovery.read(ServerDiscovery.file(dataDir(o, Environment.current())));
    }

    /**
     * The launcher a fresh start of the shared server would run now, and its version, as {@link #connect(Options)}
     * would choose it with {@code options} were no server running (#1451): found by the same lookup
     * ({@value #SERVER_COMMAND_ENV}, the account's install record, the install paths, the machine's record, then
     * {@link Options.Builder#serverCommand}), and an installed launcher whose record says a version below the range
     * passed over for the app's own as {@link Options.Builder#olderInstall} would have it. So an app joined to a server
     * that has run since before an update can tell that another version is installed, and, when that version is in
     * its range ({@link Options.Builder#versions}), older or newer, offer a restart: {@link #stop(Options, Stop)} once
     * idle, then {@link #connect(Options)} (F4J-001 Rule 4.4). One outside the range would only bring back a server
     * {@code connect} refuses. Compare with this rather than the server's {@code installed_version}, which knows
     * neither the range nor {@code olderInstall}, and so names an install this app would pass over.
     *
     * <p>Nothing is run, and no server is asked: only files are read, so it is cheap enough to call at each check. A
     * launcher with no record has a null version, rather than being run to ask it; and a launcher that
     * {@code connect} would pass over only once it had run (one that exits 2 at {@code --detach}) isn't passed over
     * here. {@code olderInstall}'s listener isn't told: nothing has been passed over yet. {@code options}' data
     * directory, timeout and {@code start} aren't read.
     *
     * @return the launcher, its version and where it was found; empty when nothing would be started, as Fornax4j isn't
     *         installed and the app names no launcher of its own ({@link SharedServerException.NotInstalled}), the
     *         only install is an app's that has moved ({@link SharedServerException.InstallMoved}), or on Windows,
     *         where starting one isn't available yet
     * @throws IllegalStateException when the OS can't give the account's home, where the install is looked for
     */
    public static Optional<Installed> installed(Options options) {
        return installed(Objects.requireNonNull(options, "options"), Environment.current());
    }

    /** {@link #installed(Options)} on the machine {@code env} says. */
    static Optional<Installed> installed(Options o, Environment env) {
        if (windows(env)) return Optional.empty();   // connect starts none there yet
        try {
            Found l = found(o.serverCommand(), env);
            if (tooOld(l, o) != null)
                return Optional.of(new Installed(named(o.serverCommand(), "serverCommand", List.of()), null,
                        Installed.Source.APP));
            return Optional.of(new Installed(l.path(), InstallRecord.shownVersion(l.version()), l.source()));
        } catch (NotInstalled e) {   // InstallMoved too
            return Optional.empty();
        }
    }

    /**
     * The launcher a fresh start of the shared server would run ({@link #installed(Options)}).
     *
     * @param launcher the launcher, a full path; not for showing to others, as it may name the user's home folder
     * @param version  the version its install record gives, stripped; null where nothing records one (an install from
     *                 before the record, {@value SharedServer#SERVER_COMMAND_ENV}'s launcher, or the app's own), and
     *                 where what it records isn't a version ({@link CompatibilityLine#of} reads none), as a record may
     *                 say anything
     * @param source   where it was found
     */
    public record Installed(Path launcher, String version, Source source) {
        public Installed {
            Objects.requireNonNull(launcher, "launcher");
            Objects.requireNonNull(source, "source");
        }

        /** Where {@link #installed(Options)} found the launcher. */
        public enum Source {
            /**
             * Fornax4j's install: the launcher the account's install record names, one at an install path
             * ({@link SharedServer#installPaths}), or the one the machine's record names.
             */
            INSTALLED,
            /** The app's own {@link Options.Builder#serverCommand}: none is installed, or the install was passed over. */
            APP,
            /** {@value SharedServer#SERVER_COMMAND_ENV}'s, an operator's or a test's, which comes before any other. */
            OVERRIDE
        }
    }

    /** Whether {@code env} is Windows', where starting the shared server isn't available yet. */
    private static boolean windows(Environment env) {
        return env.osName() != null && env.osName().toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /** {@link #connect(Options)} on the machine {@code env} says. */
    static RunningServer connect(Options o, Environment env) {
        long deadline = System.nanoTime() + o.timeout().toNanos();
        RunningServer s = join(o, env, deadline);
        register(s, o, deadline);
        return s;
    }

    /** {@link #connect(Options, Environment)} but for the registration: the server found or started, and checked. */
    private static RunningServer join(Options o, Environment env, long deadline) {
        VersionRange wanted = o.range();
        Path data = dataDir(o, env);
        Optional<RunningServer> found = find(data, o.timeout(), deadline);
        if (found.isPresent()) return checked(found.get(), wanted, deadline);
        if (!o.start()) throw new NotRunning(data.toString());
        if (windows(env))
            throw new UnsupportedOperationException("starting the shared Fornax4j server isn't available on Windows "
                    + "yet, and none is running for " + data + ": start one with fornax server, then connect joins it");
        return checked(start(found(o.serverCommand(), env), o, env, data, deadline), wanted, deadline);
    }

    /**
     * The server for {@code data} ({@link ServerDiscovery#find(Path)}); or, while the data directory's lock is held
     * ({@link ServerLock#locked}) by a server that hasn't proved itself (one running too busy to answer in time, or one
     * still starting, with no {@code server.json} yet), that one, looked for again until it answers or
     * {@code deadline}. Empty when there is none, or the lock has been let go, for a server to be started: a launcher's
     * run while it is held would only start a second server that waits on the lock, then exits 3 (#1215).
     *
     * @throws ServerBusy    when it hasn't answered by {@code deadline}, and {@code server.json} names it, alive; it is
     *                       left running
     * @throws StartTimedOut when it hasn't served by {@code deadline}, and isn't named: one still starting goes on
     */
    static Optional<RunningServer> find(Path data, Duration timeout, long deadline) {
        while (true) {
            Optional<RunningServer> s = ServerDiscovery.find(data);
            if (s.isPresent()) return s;
            if (!ServerLock.locked(data)) return Optional.empty();
            if (System.nanoTime() - deadline >= 0) throw holding(data, timeout, "a Fornax4j server holds "
                    + ServerLock.file(data) + " and hasn't served yet; nothing was started beside it");
            pause(data);
        }
    }

    /**
     * The failure for the server holding {@code data}'s lock that hasn't proved itself within {@code timeout}: a
     * {@link ServerBusy} naming it when its {@code server.json} names a live process ({@link ServerLock#busy}), else a
     * {@link StartTimedOut} with {@code said}, as one still starting.
     */
    private static SharedServerException holding(Path data, Duration timeout, String said) {
        return ServerLock.busy(data).<SharedServerException>map(b -> new ServerBusy(b.url(), b.pid(), timeout))
                .orElseGet(() -> new StartTimedOut(timeout, said));
    }

    /** {@link #POLL}'s sleep between looks at {@code data}'s server, failing as interrupted. */
    private static void pause(Path data) {
        try {
            Thread.sleep(POLL);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SharedServerException("interrupted waiting for the Fornax4j server for " + data);
        }
    }

    /**
     * An installed launcher passed over for the app's own ({@link Options.Builder#olderInstall}), as the app is told
     * of it: so that it can say so, and offer to update the install.
     *
     * @param launcher the installed launcher, as a path
     * @param version  the version its install record gives, or null for an install from before the record
     * @param reason   why it was passed over, in words for a log line: "it is version 0.4.8, older than
     *                 [0.4.9,0.5)", or "it has no --detach (exit 2)"
     */
    public record OlderInstall(Path launcher, String version, String reason) {
        public OlderInstall {
            Objects.requireNonNull(launcher, "launcher");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /**
     * Starts the server with {@code l}, or, when it is an installed launcher too old for this app and the app asked
     * for that ({@link Options.Builder#olderInstall}), with the app's own {@link Options.Builder#serverCommand}: one
     * whose install record says a version below the range, passed over before it runs, so that no server older than
     * the app wants is started; or one that exits 2 at {@code --detach}, a usage mistake connect never makes, so a
     * launcher from before {@code --detach} (whose install has no record either). The app is told which, and why,
     * before its own runs. A server a launcher of no recorded version starts that turns out too old is refused by its
     * version after, as any is ({@link #checked}), and left running: it serves already, and is other apps' too.
     */
    static RunningServer start(Found l, Options o, Environment env, Path data, long deadline) {
        OlderInstall older = tooOld(l, o);
        if (older != null) return startBundled(older, o, env, data, deadline);
        boolean mayPass = mayPass(l, o);
        try {
            return start(l.path(), o, env, data, deadline);
        } catch (ServerStartFailed e) {
            if (!mayPass || e.exitCode() != USAGE) throw e;
            return startBundled(new OlderInstall(l.path(), l.version(), "it has no --detach (exit 2)"), o, env, data,
                    deadline);
        }
    }

    /**
     * The installed launcher {@code l}, passed over before it runs for the app's own, when its install record says a
     * version below {@code o}'s range and the app asked for that ({@link Options.Builder#olderInstall}); else null.
     * What {@link #start(Found, Options, Environment, Path, long)} and {@link #installed(Options)} both decide by.
     */
    static OlderInstall tooOld(Found l, Options o) {
        if (!mayPass(l, o) || l.version() == null || !o.range().below(l.version())) return null;
        return new OlderInstall(l.path(), l.version(), "it is version " + l.version() + ", older than " + o.range());
    }

    /**
     * Whether {@code l} may be passed over for the app's own launcher: an installed one, when the app asked for that
     * and names a launcher of its own that isn't {@code l}.
     */
    private static boolean mayPass(Found l, Options o) {
        return l.source() == Installed.Source.INSTALLED && o.olderInstall() != null && o.serverCommand() != null
                && !l.path().equals(o.serverCommand().toAbsolutePath());
    }

    /** {@code older} told to the app, then the server started with the app's own launcher. */
    private static RunningServer startBundled(OlderInstall older, Options o, Environment env, Path data,
                                              long deadline) {
        Path bundled = named(o.serverCommand(), "serverCommand", List.of());
        o.olderInstall().accept(older);
        return start(bundled, o, env, data, deadline);
    }

    // ---- the launcher ----

    /**
     * The launcher to start the server with, the first of: {@value #SERVER_COMMAND_ENV}, an override for tests and
     * operators; the one the install record names ({@link #installRecord}); the first of {@link #installPaths} that is
     * an executable file reached by a path no one else may change ({@link #untrusted}), for an install from before the
     * record; then the one the machine's record names ({@link #systemRecord}), one a package installed for all users;
     * and last {@code named} ({@link Options.Builder#serverCommand}), the
     * app's own bundled launcher, for a machine where Fornax4j isn't installed. An installed launcher comes before the
     * app's, as every app that bundles one would otherwise start the server of its own bundled version, and the user's
     * install, which they keep up to date, would serve only apps that bundle none. One named, by the variable or the
     * option, that isn't an executable file is a mistake, said once it is reached, rather than passed over.
     * {@code PATH} is never searched, and the launcher is run by its full path, so that a program of the same name
     * elsewhere is never run in its place.
     *
     * @throws NotInstalled when there is none, listing where it looked and why any installed one was refused
     */
    static Path launcher(Path named, Environment env) { return found(named, env).path(); }

    /**
     * A launcher {@link #launcher} found, and where: {@code INSTALLED} for the install record's, one of
     * {@link #installPaths} or the machine's record's, with the record's {@code version} (null for none), as
     * {@link Options.Builder#olderInstall} may pass one over; {@code OVERRIDE} for {@value #SERVER_COMMAND_ENV}'s and
     * {@code APP} for the app's own, with none.
     */
    record Found(Path path, Installed.Source source, String version) {}

    /** {@link #launcher}, saying where it was found. */
    static Found found(Path named, Environment env) {
        String fromEnv = env.get(SERVER_COMMAND_ENV);
        if (fromEnv != null) {
            try {
                return new Found(named(Path.of(fromEnv), SERVER_COMMAND_ENV, List.of()), Installed.Source.OVERRIDE, null);
            } catch (InvalidPathException e) {
                throw new NotInstalled(SERVER_COMMAND_ENV + " is no path: " + fromEnv, List.of(fromEnv));
            }
        }
        List<String> searched = new ArrayList<>(), refused = new ArrayList<>();
        List<Moved> moved = new ArrayList<>();
        Optional<InstallRecord> recorded = installRecord(env, searched, refused, moved);
        if (recorded.isPresent()) return new Found(recorded.get().launcher(), Installed.Source.INSTALLED,
                recorded.get().version());
        for (Path p : installPaths(env)) {
            searched.add(p.toString());
            if (!launchable(p)) continue;
            String why = untrusted(p);
            if (why == null) return new Found(p, Installed.Source.INSTALLED, null);
            refused.add(p + " " + why);
        }
        Path machine = env.systemRecord();
        if (machine != null) {
            searched.add(machine.toString());
            if (Files.exists(machine, LinkOption.NOFOLLOW_LINKS)) {
                Optional<InstallRecord> r = installRecord(machine, true, refused, moved);
                if (r.isPresent()) return new Found(r.get().launcher(), Installed.Source.INSTALLED,
                        r.get().version());
            }
        }
        String refusals = refused.isEmpty() ? "" : "; refused " + String.join("; and ", refused);
        if (named != null) {
            try { return new Found(named(named, "serverCommand", searched), Installed.Source.APP, null); }
            catch (NotInstalled e) {
                throw refusals.isEmpty() ? e : new NotInstalled(e.getMessage() + refusals, e.searched());
            }
        }
        if (!moved.isEmpty()) {
            Moved m = moved.getFirst();
            throw new InstallMoved("no Fornax4j server is running, and the app the install record " + m.record()
                    + " names, " + m.app() + ", has moved or been removed since it was last opened: open it once to "
                    + "fix this, or install Fornax4j (fornax4j.org); also looked at " + String.join(" and ", searched)
                    + " (not on PATH)" + refusals, searched, m.record().toString(), m.app().toString());
        }
        throw new NotInstalled("Fornax4j isn't installed, and no Fornax4j server is running: looked for its launcher "
                + "at " + String.join(" and ", searched) + " (not on PATH)" + refusals + "; install it (fornax4j.org), "
                + "or name an app's own with serverCommand or " + SERVER_COMMAND_ENV, searched);
    }

    /**
     * {@code p}, made absolute, if it is an executable file; else the failure that names it as {@code setting}'s,
     * {@code before} (the places looked at first) and it as where it looked.
     */
    private static Path named(Path p, String setting, List<String> before) {
        Path abs = p.toAbsolutePath();
        if (launchable(abs)) return abs;
        List<String> searched = new ArrayList<>(before);
        searched.add(abs.toString());
        throw new NotInstalled("the launcher " + setting + " names, " + abs + ", isn't an executable file"
                + (before.isEmpty() ? "" : ", and none is installed at " + String.join(" or ", before)), searched);
    }

    /** What a refusal of an installed launcher ({@link #untrusted}) calls it. */
    static final String LAUNCHER_FILE = "the Fornax4j launcher";

    /**
     * Why the installed launcher at {@code p} isn't run, or null when it is safe to: on POSIX, as sshd's StrictModes
     * has it ({@link StrictModes#walk}), every directory on its path and every link to it is root's or this user's
     * and written by no one else, and so is the file it resolves to. The install paths are found, not named, and are
     * run with this user's environment: whoever else could change one (a shared {@code FORNAX_BIN_DIR}, a link into
     * a folder others write) could run what they liked as this user, and be given the server's token after. An app's
     * own {@link Options.Builder#serverCommand} and {@value #SERVER_COMMAND_ENV} are named, so are the app's and the
     * operator's to keep safe, as the app's own jars are. Off POSIX nothing is checked.
     */
    static String untrusted(Path p) {
        if (!p.getFileSystem().supportedFileAttributeViews().contains("unix")) return null;
        int me = StrictModes.processUid();
        try {
            String why = StrictModes.unsafeFile(StrictModes.walk(p, me, LAUNCHER_FILE), me, "change what it runs");
            return why == null ? null : "as it " + why;
        } catch (IllegalArgumentException e) {
            return "as it " + e.getMessage();
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return "as it couldn't be checked (" + e.getMessage() + ")";
        }
    }

    /** Whether {@code p} is a file this process may run, links followed: {@code ~/.local/bin/fornax} is one. */
    private static boolean launchable(Path p) { return Files.isRegularFile(p) && Files.isExecutable(p); }

    /**
     * The launcher the install record names ({@link InstallRecord}, {@code ~/.local/share/fornax/install.json} under
     * the account's home, which install.sh writes whatever {@code FORNAX_HOME} says), when it is one to run: the record, its folder and the folders above taken only when no one
     * else could change them ({@link InstallRecord#read}), of a format this code reads, naming a launcher by its full
     * path that is an executable file and passes {@link #untrusted} as the installed paths do. A record that isn't
     * taken, for any of those reasons, is passed over for {@link #installPaths} and the machine's record, and why is added to {@code refused}
     * for the failure should nothing else be found; its path is added to {@code searched} either way. Each of
     * {@link InstallRecord#recordHomes} is looked in, in order, from the account's home ({@link AccountHome}), so that
     * an app whose {@code HOME} or {@code user.home} is a sandbox's still finds the user's install: the account's
     * {@code ~/.local/share/fornax}, then the legacy {@code $FORNAX_HOME} (where install.sh up to 0.4.8 wrote it), else
     * {@code $XDG_DATA_HOME/fornax}; the first record there is the one read. None is read on Windows, which has no installer yet.
     *
     * <p>The record's {@code version} isn't checked against {@link Options.Builder#versions}: a record of a version
     * on another line is still the one run, and the server it starts is refused by its version after, as any
     * running one is, with the version found and the range wanted. Passing it over would find the same install again
     * at {@code current}, or else start the app's bundled launcher in place of the user's install, which every other
     * app would then share at the bundled version; and the server's own word on its version, over the connection
     * connect attested, is the one to check, not a file's.
     */
    static Optional<InstallRecord> installRecord(Environment env, List<String> searched, List<String> refused) {
        return installRecord(env, searched, refused, new ArrayList<>());
    }

    /** {@link #installRecord(Environment, List, List)}, adding a record whose app has gone to {@code moved}. */
    static Optional<InstallRecord> installRecord(Environment env, List<String> searched, List<String> refused,
                                                 List<Moved> moved) {
        for (Path home : InstallRecord.recordHomes(env::get, env.osName(), env.home())) {
            Path file = home.resolve(InstallRecord.FILE);
            searched.add(file.toString());
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) continue;
            return installRecord(file, false, refused, moved);
        }
        return Optional.empty();
    }

    /**
     * A record that names an app ({@link InstallRecord#app}) whose folder has gone, or whose launcher has: the app was
     * moved or removed since it last wrote the record, so it is passed over, and said ({@link InstallMoved}) when
     * nothing else is found.
     */
    record Moved(Path record, Path app) {}

    /**
     * The record at {@code file}, the account's or ({@code machine}) the machine's ({@link InstallRecord#readMachine}),
     * as {@link #installRecord(Environment, List, List)} takes it.
     */
    private static Optional<InstallRecord> installRecord(Path file, boolean machine, List<String> refused,
                                                         List<Moved> moved) {
        InstallRecord record;
        try {
            Optional<InstallRecord> read = machine ? InstallRecord.readMachine(file) : InstallRecord.read(file);
            if (read.isEmpty()) return Optional.empty();
            record = read.get();
        } catch (IllegalArgumentException e) {
            refused.add("the install record " + file + " as it " + e.getMessage());
            return Optional.empty();
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            refused.add("the install record " + file + " as it couldn't be read (" + e.getMessage() + ")");
            return Optional.empty();
        }
        Path launcher = record.launcher();
        if (record.app() != null && (!Files.isDirectory(record.app()) || !launchable(launcher))) {
            moved.add(new Moved(file, record.app()));
            return Optional.empty();
        }
        if (!launchable(launcher)) {
            refused.add("the install record " + file + " as the launcher it names, " + launcher + ", isn't an "
                    + "executable file");
            return Optional.empty();
        }
        String why = untrusted(launcher);
        if (why != null) {
            refused.add("the launcher the install record " + file + " names, " + launcher + ", " + why);
            return Optional.empty();
        }
        return Optional.of(record);
    }

    /**
     * Where install.sh puts the launcher, in the order looked at: {@code current/bin/fornax} in each of
     * {@link InstallRecord#homes} ({@code $FORNAX_HOME}; else {@code ~/.local/share/fornax}, then
     * {@code $XDG_DATA_HOME/fornax}, where install.sh installed up to 0.4.8), the version it installed; then {@code $FORNAX_BIN_DIR/fornax}
     * ({@code ~/.local/bin/fornax} by default), its link to that, or a {@code fornax} an app such as Fornax4j Studio
     * put there. {@code ~} is the account's home from the OS ({@link AccountHome}), never {@code HOME} or
     * {@code user.home}; {@code FORNAX_HOME} and {@code FORNAX_BIN_DIR} are the caller's choices, and taken. A variable
     * that isn't a full path is taken as unset, as {@link ServerDiscovery#defaultDataDir} takes {@code XDG_DATA_HOME}.
     */
    static List<Path> installPaths(Environment env) {
        List<Path> paths = new ArrayList<>();
        List<Path> homes = InstallRecord.homes(env::get, env.osName(), env.home());
        // Windows has no install home yet, so no record; its launcher is looked for where install.sh's rule puts it
        for (Path h : homes.isEmpty() ? List.of(InstallRecord.installHome(env::get, env.home())) : homes)
            paths.add(h.resolve("current").resolve("bin").resolve("fornax"));
        Path bin = InstallRecord.absolute(env.get("FORNAX_BIN_DIR"));
        if (bin == null) bin = Path.of(env.home()).resolve(".local").resolve("bin");
        paths.add(bin.resolve("fornax"));
        return List.copyOf(paths);
    }

    /**
     * Where the machine's install record is looked for on {@code osName}, after the account's own record and places:
     * {@code /usr/share/fornax4j/install.json} on Linux, which a package installed for all users writes (Fornax4j
     * Studio's rpm and deb, later the fornax4j package), naming its launcher; under {@code root} in place of {@code /}
     * when that isn't null (a test's stand-in, {@link AccountHome#systemRoot}, so that a machine's own install is never
     * run by Fornax4j's tests). Null elsewhere: on macOS and Windows an app can be moved, so it writes the account's
     * record on each launch instead ({@link InstallRecord#app}).
     */
    static Path systemRecord(String osName, String root) { return InstallRecord.machineRecord(osName, root); }

    // ---- starting one ----

    /**
     * Runs {@code <launcher> server --detach} and returns the server it started, found again; or, when another start
     * won the race (exit 3), that one's.
     */
    static RunningServer start(Path launcher, Options o, Environment env, Path data, long deadline) {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new StartTimedOut(o.timeout(), "");
        long waitSeconds = Math.max(1, (left + 999_999_999L) / 1_000_000_000L);
        List<String> cmd = new ArrayList<>(List.of(launcher.toString()));
        cmd.addAll(arguments(waitSeconds, data));
        SharedLocations shared = sharedFor(o, env, data);
        var pb = new ProcessBuilder(cmd);
        pb.environment().clear();
        pb.environment().putAll(childEnvironment(env, shared, launcher));
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new ServerStartFailed("couldn't run " + launcher + " (" + e.getMessage() + ")", launcher.toString(),
                    -1, "");
        }
        Output out = Output.read(p.getInputStream(), "stdout"), err = Output.read(p.getErrorStream(), "stderr");
        int code;
        try {
            try { p.getOutputStream().close(); }   // stdin: nothing to read
            catch (IOException ignored) { /* it has gone already */ }
            if (!p.waitFor(left + o.grace().toNanos(), TimeUnit.NANOSECONDS)) {
                // only the launcher: a server it started, still starting, goes on as one that exits 4 leaves it
                p.destroyForcibly();
                throw new StartTimedOut(o.timeout(), err.tail(TAIL_LINES));
            }
            code = p.exitValue();
            out.await(Duration.ofSeconds(1));
            err.await(Duration.ofSeconds(1));
        } catch (InterruptedException e) {
            // the caller stops waiting, the start doesn't: a launcher killed before it has started the server would
            // leave none for the next caller, so it runs on, and is killed only past its wait and grace, as above
            long until = deadline + o.grace().toNanos();
            Thread.ofVirtual().name("fornax-shared-server-launcher").start(() -> {
                try {
                    if (!p.waitFor(until - System.nanoTime(), TimeUnit.NANOSECONDS)) p.destroyForcibly();
                } catch (InterruptedException never) {
                    p.destroyForcibly();
                }
            });
            Thread.currentThread().interrupt();
            throw new SharedServerException("interrupted waiting for " + launcher + " server --detach");
        }
        String said = err.tail(TAIL_LINES);
        return switch (code) {
            // serving: but the server to use is the one the data directory attests, never what was printed
            case SERVING -> await(data, deadline).orElseThrow(() -> new ServerStartFailed(launcher + " server --detach "
                    + "said it serves, but no server answers for " + data, launcher.toString(), code, said));
            // another start's server holds the data directory: join it, once it serves; one that was running all
            // along, too busy to answer, is said as such
            case ALREADY_RUNNING -> await(data, deadline).orElseThrow(() -> holding(data, o.timeout(), said));
            case STILL_STARTING -> throw new StartTimedOut(o.timeout(), said);
            case USAGE -> throw new ServerStartFailed(launcher + " server --detach refused its arguments as a usage "
                    + "mistake (exit 2), which connect never makes: is it a Fornax4j launcher of a version with "
                    + "--detach?", launcher.toString(), code, said);
            case FAILED -> throw new ServerStartFailed("the Fornax4j server " + launcher + " started exited before "
                    + "serving (exit 1)", launcher.toString(), code, said);
            default -> throw new ServerStartFailed(launcher + " server --detach exited with code " + code,
                    launcher.toString(), code, said);
        };
    }

    /** Whether a shared server's config that isn't taken has been said, so it is said once in this JVM. */
    private static final java.util.concurrent.atomic.AtomicBoolean CONFIG_WARNED = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * The shared server's locations when {@code data} is its data directory, else null. A config that isn't taken
     * fails only where {@code data} could be the shared one: for a data directory named ({@link Options#dataDir},
     * {@value ServerDiscovery#DATA_DIR_ENV}) it is logged once, as a warning, and the server started as the app's own;
     * an unnamed one has failed already, finding its data directory.
     */
    static SharedLocations sharedFor(Options o, Environment env, Path data) {
        try {
            SharedLocations l = env.locations();
            return l.isShared(data) ? l : null;
        } catch (IllegalStateException e) {
            if (o.dataDir() == null && env.get(ServerDiscovery.DATA_DIR_ENV) == null) throw e;
            if (CONFIG_WARNED.compareAndSet(false, true))
                System.getLogger(SharedServer.class.getName()).log(System.Logger.Level.WARNING, e.getMessage()
                        + "; the data directory " + data + " is named, so its server is started as one of its own");
            return null;
        }
    }

    /** Whether the variables the shared server ignores have been said, so they are said once in this JVM. */
    private static final java.util.concurrent.atomic.AtomicBoolean IGNORED_WARNED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * The launcher's environment: this process's, but {@link #CLEARED}; and for the shared server, only what
     * {@link SharedLocations#SERVER_ENVIRONMENT} passes, with {@code shared}'s model cache and model folders in place
     * of this app's ({@link SharedLocations#serverEnvironment}), so that the server's locations, and what it runs, are
     * the account's whatever this app's environment says, a launcher of a version from before {@link SharedLocations}
     * included; {@code JAVA_HOME} too when {@code launcher} has no Java written in
     * ({@link SharedLocations#serverEnvironment(Map, Path)}). Before that, what this app's environment says that the
     * shared server ignores ({@link SharedLocations#launcherNotes}, its fine-tune sets {@code sets}: its cache and
     * token variables, the GPU drivers' loading variables and {@code HOME}, #1276) is said on {@code warn}, as one
     * message. On Linux and macOS its
     * {@code HOME} is {@code accountHome}'s, the account's home, never this app's (#1276). Null {@code shared} for a
     * server of the app's own data directory, whose locations are the app's environment's, and whose {@code HOME} is
     * the app's.
     */
    static Map<String, String> childEnvironment(Map<String, String> env, SharedLocations shared, Path sets,
            Path launcher, Supplier<String> accountHome, Consumer<String> warn) {
        Map<String, String> child = new HashMap<>(env);
        child.keySet().removeAll(CLEARED);
        if (shared != null) {
            String os = System.getProperty("os.name");
            String ignored = String.join("; ", shared.launcherNotes(env::get, sets, os, accountHome));
            if (!ignored.isEmpty()) warn.accept(ignored);
            shared.serverEnvironment(child, launcher, os, accountHome);
        }
        return child;
    }

    /**
     * {@link #childEnvironment(Map, SharedLocations, Path, Path, Supplier, Consumer)} with {@code env}'s account home,
     * said once in this JVM, as a warning.
     */
    static Map<String, String> childEnvironment(Environment env, SharedLocations shared, Path launcher) {
        return childEnvironment(env.variables(), shared, sets(env, shared), launcher, env::home, m -> {
            if (IGNORED_WARNED.compareAndSet(false, true))
                System.getLogger(SharedServer.class.getName()).log(System.Logger.Level.WARNING, m);
        });
    }

    /**
     * The fine-tune sets the shared server uses, for {@code env}'s OS and account home ({@link SharedLocations#setsInUse},
     * as the server finds them, whatever {@code shared}'s {@code data-dir}), which the launcher says what it ignores
     * beside ({@link SharedLocations#ignoredVariables}); null for no shared server.
     */
    static Path sets(Environment env, SharedLocations shared) {
        return shared == null ? null : SharedLocations.setsInUse(env.osName(), env.home());
    }

    /**
     * The server for {@code data}, looked for until {@code deadline} (at least once): the server a start reports
     * serving has attested already, so is found at once, but the one a start lost the race to may still be starting.
     */
    static Optional<RunningServer> await(Path data, long deadline) {
        while (true) {
            Optional<RunningServer> s = ServerDiscovery.find(data);
            if (s.isPresent() || System.nanoTime() - deadline >= 0) return s;
            pause(data);
        }
    }

    /**
     * The end of what a launcher writes to one of its streams, read on a virtual thread of its own so that neither
     * stream fills and blocks it, and kept to its last {@link #MAX_OUTPUT} bytes.
     */
    private static final class Output {
        private final byte[] kept = new byte[MAX_OUTPUT];
        private int length;
        private Thread reader;

        static Output read(InputStream in, String name) {
            Output o = new Output();
            o.reader = Thread.ofVirtual().name("fornax-shared-server-" + name).start(() -> {
                byte[] b = new byte[8192];
                try (in) {
                    for (int n; (n = in.read(b)) > 0; ) o.add(b, n);
                } catch (IOException ignored) {
                    // the launcher has gone
                }
            });
            return o;
        }

        private synchronized void add(byte[] b, int n) {
            if (n >= kept.length) {
                System.arraycopy(b, n - kept.length, kept, 0, kept.length);
                length = kept.length;
                return;
            }
            int drop = Math.max(0, length + n - kept.length);
            if (drop > 0) {
                System.arraycopy(kept, drop, kept, 0, length - drop);
                length -= drop;
            }
            System.arraycopy(b, 0, kept, length, n);
            length += n;
        }

        /**
         * Waits up to {@code limit} for the stream to end: a process the launcher left behind may hold it open, and
         * what was written before then is what is wanted.
         */
        void await(Duration limit) throws InterruptedException { reader.join(limit); }

        /** Its last {@code lines} lines. */
        synchronized String tail(int lines) {
            List<String> all = new String(kept, 0, length, StandardCharsets.UTF_8).lines().toList();
            return String.join("\n", all.subList(Math.max(0, all.size() - lines), all.size()));
        }
    }

    /**
     * What the launcher is run with after its path: {@code server --detach --wait N --data-dir DIR}, the data
     * directory always, the shared server's too: a launcher from before #1261 would otherwise resolve the old place,
     * under {@code XDG_DATA_HOME} or {@code LOCALAPPDATA}. A {@code --detach} given the shared server's data
     * directory is still a plain one, which the installed user unit or launchd agent serves.
     */
    static List<String> arguments(long waitSeconds, Path dataDir) {
        return List.of("server", "--detach", "--wait", Long.toString(waitSeconds), "--data-dir", dataDir.toString());
    }

    // ---- the version ----

    /**
     * Registers the app {@code o} names ({@link Options.Builder#client}) with {@code s}, a server attested already, as
     * F4J-001 Rule 5.1 has it: {@code POST /v1/clients} with its id, name and the range connect checks
     * ({@link Options#range}), and the server's token, waited for as the version is ({@link #infoWait}). Best effort:
     * a server from before registration (a 404) is passed over quietly, and any other failure is logged and passed
     * over, so it never fails the connect. Nothing for options with no client.
     */
    static void register(RunningServer s, Options o, long deadline) {
        if (o.clientId() == null) return;
        System.Logger logger = System.getLogger(SharedServer.class.getName());
        Duration t = infoWait(deadline);
        String body = Json.write(Json.obj("id", o.clientId(),
                "name", o.clientName(), "versions", o.range().toString()));
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(t).proxy(HttpClient.Builder.NO_PROXY).build()) {
            var request = HttpRequest.newBuilder(URI.create(s.url() + "/v1/clients")).timeout(t)
                    .header("Authorization", "Bearer " + s.token().reveal())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
            var reply = http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            int status;
            try {
                status = reply.get(t.toNanos(), TimeUnit.NANOSECONDS).statusCode();
            } catch (TimeoutException | ExecutionException e) {
                reply.cancel(true);
                Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
                logger.log(System.Logger.Level.WARNING, "couldn't register " + o.clientId() + " with the Fornax4j "
                        + "server at " + s.url() + ", POST /v1/clients: " + (cause.getMessage() != null
                        ? cause.getMessage() : cause.getClass().getSimpleName()) + "; going on without it");
                return;
            } catch (InterruptedException e) {
                reply.cancel(true);
                Thread.currentThread().interrupt();
                logger.log(System.Logger.Level.WARNING, "interrupted registering " + o.clientId() + " with the "
                        + "Fornax4j server at " + s.url() + "; going on without it");
                return;
            }
            if (status == 404)   // a server from before registration (#1450)
                logger.log(System.Logger.Level.DEBUG, "the Fornax4j server at " + s.url() + " takes no registration "
                        + "(POST /v1/clients answered 404): it is from before it");
            else if (status != 200)
                logger.log(System.Logger.Level.WARNING, "the Fornax4j server at " + s.url() + " didn't register "
                        + o.clientId() + ": POST /v1/clients answered " + status + "; going on without it");
        } catch (RuntimeException e) {   // a URL or header the client refuses: never the connect's failure
            logger.log(System.Logger.Level.WARNING, "couldn't register " + o.clientId() + " with the Fornax4j server "
                    + "at " + s.url() + ": " + e.getClass().getSimpleName() + "; going on without it");
        }
    }

    /**
     * How long a call made as connect ends (the version, the registration) waits: {@link #INFO_TIMEOUT} at most, what
     * is left before {@code deadline} where that is less, and at least a second, should the deadline be close.
     */
    private static Duration infoWait(long deadline) {
        Duration left = Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
        return left.compareTo(INFO_TIMEOUT) > 0 ? INFO_TIMEOUT
                : left.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : left;
    }

    /**
     * {@code s}, once its version is in {@code wanted}: the version it says in {@code GET /v1/info}, sent its token as
     * every route takes it, or for a server from before that route (a 404), the version in its {@code server.json}.
     * Not asked when {@code wanted} checks nothing.
     */
    static RunningServer checked(RunningServer s, VersionRange wanted, long deadline) {
        if (!wanted.checks()) return s;
        String version = version(s, deadline);
        if (!wanted.contains(version)) throw new IncompatibleServer(version, wanted.toString(), s.url(), s.pid());
        return s;
    }

    /**
     * The version {@code s} says it is, by {@code GET /v1/info}, waited for {@link #INFO_TIMEOUT} at most (and at least
     * a second, should the deadline be close); its {@code server.json}'s for a 404. Never through a proxy, which the
     * JVM's default selector may name for loopback too, as {@link ServerDiscovery} has it.
     */
    static String version(RunningServer s, long deadline) {
        Duration t = infoWait(deadline);
        URI info = URI.create(s.url() + "/v1/info");
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(t).proxy(HttpClient.Builder.NO_PROXY).build()) {
            var request = HttpRequest.newBuilder(info).timeout(t)
                    .header("Authorization", "Bearer " + s.token().reveal()).GET().build();
            var reply = http.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            HttpResponse<String> r;
            try {
                r = reply.get(t.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException | ExecutionException e) {
                reply.cancel(true);
                Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
                throw new SharedServerException("couldn't ask the Fornax4j server at " + s.url() + " (pid " + s.pid()
                        + ") its version, GET /v1/info: " + (cause.getMessage() != null ? cause.getMessage()
                        : cause.getClass().getSimpleName()), cause);
            } catch (InterruptedException e) {
                reply.cancel(true);
                Thread.currentThread().interrupt();
                throw new SharedServerException("interrupted asking the Fornax4j server at " + s.url()
                        + " its version");
            }
            if (r.statusCode() == 404) return s.version();   // a server from before /v1/info (#1187)
            Object version = r.statusCode() == 200 ? Json.get(parse(r.body()), "version") : null;
            if (version instanceof String v) return v;
            throw new SharedServerException("the Fornax4j server at " + s.url() + " (pid " + s.pid() + ") didn't say "
                    + "its version: GET /v1/info answered " + r.statusCode()
                    + (r.statusCode() == 200 ? " without one" : ""));
        }
    }

    /** {@code body} as JSON, or null for something else. */
    private static Object parse(String body) {
        try { return Json.parse(body); }
        catch (IllegalArgumentException e) { return null; }
    }

    // ---- the options ----

    /**
     * How {@link SharedServer#connect} joins the shared server: which versions it takes, how long it waits for one to
     * start, which data directory's, which launcher starts it, and whether to start one at all. Immutable; from
     * {@link #builder()}, or {@link #defaults()}.
     */
    public static final class Options {
        private final String versions;
        private final Duration timeout;
        private final Path dataDir;
        private final Path serverCommand;
        private final boolean start;
        private final VersionRange range;
        private final Duration grace;
        private final java.util.function.Consumer<OlderInstall> olderInstall;
        private final Consumer<RunningServer> onRejoin;
        private final String clientId, clientName;

        private Options(Builder b) {
            this.versions = b.versions;
            this.timeout = b.timeout;
            this.dataDir = b.dataDir;
            this.serverCommand = b.serverCommand;
            this.start = b.start;
            this.range = b.versions != null ? VersionRange.parse(b.versions)
                    : VersionRange.forClient(b.clientVersionSet ? b.clientVersion : clientVersion());
            this.grace = b.grace;
            this.olderInstall = b.olderInstall;
            this.onRejoin = b.onRejoin;
            this.clientId = b.clientId;
            this.clientName = b.clientName;
        }

        /** {@code o} as it is, but for {@link #start}. */
        private Options(Options o, boolean start) {
            this.versions = o.versions;
            this.timeout = o.timeout;
            this.dataDir = o.dataDir;
            this.serverCommand = o.serverCommand;
            this.start = start;
            this.range = o.range;
            this.grace = o.grace;
            this.olderInstall = o.olderInstall;
            this.onRejoin = o.onRejoin;
            this.clientId = o.clientId;
            this.clientName = o.clientName;
        }

        /**
         * These options, but never starting a server ({@link #start} false): how {@link Fornax#shared} joins again
         * for a download's follower, which must never start a server the user stopped.
         */
        Options notStarting() { return start ? new Options(this, false) : this; }

        /** Every default: this client's versions, 30 s, the default data directory, no launcher of the app's, start. */
        public static Options defaults() { return builder().build(); }

        public static Builder builder() { return new Builder(); }

        /** The range of versions taken, as given; null for the default ({@link Builder#versions}). */
        public String versions() { return versions; }

        /** How long to wait for a server to start. */
        public Duration timeout() { return timeout; }

        /** The data directory, or null for the default one ({@link ServerDiscovery#dataDir()}). */
        public Path dataDir() { return dataDir; }

        /** The app's own launcher, used when none is installed, or null for none ({@link Builder#serverCommand}). */
        public Path serverCommand() { return serverCommand; }

        /** Whether to start a server when none runs. */
        public boolean start() { return start; }

        /** What {@link Fornax#shared} tells of each server it joins again ({@link Builder#onRejoin}); never null. */
        public Consumer<RunningServer> onRejoin() { return onRejoin; }

        /** The app's id, as it registers with the server ({@link Builder#client}); null for none. */
        public String clientId() { return clientId; }

        /** The app's name, as it registers with the server ({@link Builder#client}); null for none. */
        public String clientName() { return clientName; }

        /**
         * The range of versions {@link SharedServer#connect} takes with these options: {@link #versions} read, or this
         * client's default ({@link Builder#versions}); never null. An app checks an installed version against it
         * ({@link VersionRange#contains}) before it offers a restart to run that version, by the same rule connect
         * uses (F4J-001 Rule 4.4).
         */
        public VersionRange range() { return range; }

        /** How long past the timeout the launcher is given to exit ({@link SharedServer#EXIT_GRACE}). */
        Duration grace() { return grace; }

        /** What is told of an installed launcher passed over; null to pass none over ({@link Builder#olderInstall}). */
        public java.util.function.Consumer<OlderInstall> olderInstall() { return olderInstall; }

        /** The options, the range as connect checks it: the one given, or the default for this client. */
        @Override public String toString() {
            return "SharedServer.Options[versions=" + range + ", timeout=" + timeout + ", dataDir=" + dataDir
                    + ", serverCommand=" + serverCommand + ", start=" + start
                    + (clientId != null ? ", client=" + clientId : "") + "]";
        }

        /**
         * This client's Fornax4j version, as its jar's manifest says it ({@code Implementation-Version}), the way the
         * server reads its own; null for classes run outside a jar (a build from source, tests).
         */
        static String clientVersion() { return SharedServer.class.getPackage().getImplementationVersion(); }

        /** Builds {@link Options}; with nothing set, the defaults. */
        public static final class Builder {
            private String versions;
            private Duration timeout = DEFAULT_TIMEOUT;
            private Path dataDir;
            private Path serverCommand;
            private boolean start = true;
            private String clientVersion;
            private boolean clientVersionSet;
            private Duration grace = EXIT_GRACE;
            private java.util.function.Consumer<OlderInstall> olderInstall;
            private Consumer<RunningServer> onRejoin = s -> {};
            private String clientId, clientName;

            private Builder() {}

            /**
             * The versions of server to take: {@code *} for any, unchecked; a compatibility line ({@code 0.4}, any
             * 0.4.x, or {@code 1}); or an interval, {@code [0.4.7,0.5)}, either bound left out for none
             * ({@code [0.4.7,)}). By default, this client's own line at its version or later ({@code [0.4.7,0.5)}
             * for 0.4.7), or {@code *} for a client with no version in its jar's manifest (a build from source,
             * tests), which has nothing to check against. A server whose version can't be read ({@code dev}, a build
             * from source) is in {@code *} alone. Null for the default.
             *
             * @throws IllegalArgumentException for anything else, such as a bare version ({@code 0.4.7}), which could
             *                                  be read as "exactly" or "or later"
             */
            public Builder versions(String range) {
                if (range != null) VersionRange.parse(range);
                this.versions = range == null ? null : range.strip();
                return this;
            }

            /**
             * How long to wait for a server to start, the launcher's run included, or for one running but busy to
             * answer: {@link SharedServer#DEFAULT_TIMEOUT} unless set. A server still starting then goes on, and is
             * found by a later connect; so does a busy one. The launcher is told the seconds left ({@code --wait},
             * rounded up), and given 10 seconds past them to say how it went before it is killed, as its own wait
             * starts only once its JVM has; so
             * connect may take up to this plus those 10 seconds, and a few more for the server it then finds to prove
             * itself and say its version.
             *
             * @throws IllegalArgumentException for none, or more than a day
             */
            public Builder timeout(Duration timeout) {
                Objects.requireNonNull(timeout, "timeout");
                if (timeout.isZero() || timeout.isNegative() || timeout.compareTo(MAX_TIMEOUT) > 0)
                    throw new IllegalArgumentException("timeout must be more than 0 and at most a day, not " + timeout);
                this.timeout = timeout;
                return this;
            }

            /**
             * The data directory whose server to join, and to start one for ({@code --data-dir}); null for the
             * default, {@value ServerDiscovery#DATA_DIR_ENV} or the shared server's ({@link SharedLocations},
             * {@link ServerDiscovery#dataDir()}), the one every app shares. Another one is another server, of the
             * app's own, whose model cache is the one the app's environment names.
             */
            public Builder dataDir(Path dataDir) {
                this.dataDir = dataDir;
                return this;
            }

            /**
             * The launcher to start the server with when Fornax4j isn't installed: an app that bundles Fornax4j names
             * its own bundled {@code fornax} here, so the server starts on a machine without it. The fallback, used
             * only when neither {@value SharedServer#SERVER_COMMAND_ENV} nor an installed launcher is found: the
             * user's install, which they keep up to date, serves every app, rather than whichever app's bundled
             * version started first. It is run as {@code <launcher> server --detach --wait N --data-dir DIR}, so it
             * must take {@code fornax}'s command line. One that isn't an executable file is a {@code NotInstalled}
             * once it is reached. Null for none.
             */
            public Builder serverCommand(Path launcher) {
                this.serverCommand = launcher;
                return this;
            }

            /**
             * Passes over an installed launcher too old for this app for its own {@link #serverCommand}, telling
             * {@code told} which and why, once, before the app's own runs (on the thread that called connect): one
             * whose install record gives a version below {@link #versions}' range (none with {@code *}), before it
             * runs; or one that exits 2 at {@code --detach}, a launcher from before that option. By default (null)
             * none is passed over, as an installed launcher serves every app, and the user keeps it up to date: an
             * app that asks for this starts its own version's server for every app instead, so it should offer to
             * update the install, which the reason given lets it explain. Only with a {@link #serverCommand}, and
             * never for {@value SharedServer#SERVER_COMMAND_ENV}'s, which an operator named. A running server is
             * never passed over: one too old is an {@code IncompatibleServer} still.
             */
            public Builder olderInstall(java.util.function.Consumer<OlderInstall> told) {
                this.olderInstall = told;
                return this;
            }

            /** Whether to start a server when none runs: true unless set; false to join one only. */
            public Builder start(boolean start) {
                this.start = start;
                return this;
            }

            /**
             * Told of each server a {@link Fornax#shared(Options)} joins again, after the shared server it was on
             * stopped or restarted (a request found it gone, or refused its token), and never of the first join: so an
             * app can say so, in a log line, say. It is told once the {@code Fornax} sends to that server, on the
             * thread of the request that found the old one gone (an async or streamed request's: a virtual thread of
             * its own), holding no lock, so it may call that {@code Fornax} itself; a server that comes back as the
             * same one (a request that couldn't connect for a moment) is told too. What it throws is dropped: the
             * request goes on. {@link #connect} itself joins once, and tells it nothing. Nothing unless set.
             */
            public Builder onRejoin(Consumer<RunningServer> listener) {
                this.onRejoin = Objects.requireNonNull(listener, "listener");
                return this;
            }

            /**
             * This client's Fornax4j version, for the default range ({@link #versions}), in place of its jar's
             * manifest's: for an app whose jar doesn't say it there (one jar of every module, with a manifest of its
             * own, as Fornax4j Studio's backend is), which would otherwise check no version at all; and for tests.
             * Null for none, which checks none.
             */
            public Builder clientVersion(String version) {
                this.clientVersion = version;
                this.clientVersionSet = true;
                return this;
            }

            /**
             * The app, as it registers with the shared server (F4J-001 Rule 5.1, #1450): {@link SharedServer#connect}
             * registers it with its {@code id}, {@code name} and {@link #versions} range once it has joined the
             * server, and each request its connection ({@link Fornax#shared(Options)}) sends names it in the
             * {@code Fornax4j-Client} header. An update prompt then names the apps an update affects, and a plugin that
             * records usage sees which app made each request. Registering is best effort: a server that refuses it, or
             * one from before registration, is still joined, and the failure logged. The name is a label the app gives,
             * not proof: every app on the shared server holds the same token. Both null for none, the default.
             *
             * @param id   the app's id, reverse-DNS ({@code org.example.app}), at most 200 characters
             * @param name its name as the person sees it, 1 to 100 characters, with no control characters
             * @throws IllegalArgumentException for an id or name that isn't one of these, or one of the two null
             */
            public Builder client(String id, String name) {
                if (id == null && name == null) {
                    this.clientId = this.clientName = null;
                    return this;
                }
                String problem = id == null || name == null ? "a client takes both an id and a name, or neither"
                        : Clients.idProblem(id) != null ? Clients.idProblem(id) : Clients.nameProblem(name);
                if (problem != null) throw new IllegalArgumentException(problem);
                this.clientId = id;
                this.clientName = name;
                return this;
            }

            /** {@link SharedServer#EXIT_GRACE} in its place: for tests. */
            Builder grace(Duration grace) {
                this.grace = Objects.requireNonNull(grace, "grace");
                return this;
            }

            public Options build() { return new Options(this); }
        }
    }

}
