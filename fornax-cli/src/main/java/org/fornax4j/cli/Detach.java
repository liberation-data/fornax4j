package org.fornax4j.cli;

import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.internal.StrictModes;
import org.fornax4j.cli.Args.UsageException;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * {@code fornax server --detach}: a server that outlives whatever started it (#1188), for an app that starts the
 * shared server when none is running (#939). The command starts itself again, the same java, class path, JVM options
 * and options without {@code --detach}, as a child that serves; waits until that child's discovery file names it and
 * it attests ({@link ServerDiscovery#find(Path)}), or it exits, or {@link #WAIT} passes; says which, and exits.
 *
 * <p>The child is cut loose from its starter in three ways, on Linux and macOS alike:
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
 * On Linux, an app's cgroup scope (a desktop app's) still holds the child, so stopping the scope stops it: an app that
 * starts the shared server prefers a systemd user unit or {@code systemd-run --user}, with this as the fallback. Not
 * on Windows yet: it is refused there ({@link #check}).
 */
final class Detach {
    private Detach() {}

    /** The flag. */
    static final String FLAG = "detach";

    /** The server's log, in this machine's folder of the data directory, beside {@value ServerDiscovery#FILE_NAME}. */
    static final String LOG_NAME = "server.log";

    /**
     * The system property the child is started with, so that {@link Main#main} gives it a session of its own: a
     * property, not an option, so it is never a command's, nor passed on to the processes the server starts.
     */
    static final String CHILD_PROPERTY = "fornax.detached";

    /**
     * How long the command waits for the child to serve: long enough for a server to start, its saved pins loaded
     * included. A child still starting then (downloading an {@code -m} model, say) is left to go on, and said so.
     */
    static final Duration WAIT = Duration.ofMinutes(2);

    /** How often it looks for the child's discovery file. */
    private static final Duration POLL = Duration.ofMillis(200);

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
     * holds already.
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
     * Refuses {@code --detach} with a {@code --host} the server writes no discovery file for: one but 127.0.0.1, ::1
     * or every interface, the hosts a client looks at (as {@code FornaxServer.Builder}'s {@code discovery()} has
     * them). This command would wait for a file that never comes, then call a server that serves still starting.
     */
    static void checkHost(String host, InetAddress address) {
        if (!(address.isAnyLocalAddress() || address.isLoopbackAddress()
                && (address instanceof Inet6Address || "127.0.0.1".equals(address.getHostAddress()))))
            throw new UsageException("--detach needs the discovery file, which a server on --host " + host
                    + " doesn't write: clients look for the server at 127.0.0.1 or ::1, so listen there or on 0.0.0.0");
    }

    /**
     * Starts the detached server: {@code a} without {@code --detach}, for the data directory {@code dataDir}, which the
     * child is given as {@value ServerDiscovery#DATA_DIR_ENV}. Called once {@code a} has passed every check a server
     * makes before it binds its port, so a mistake is said here, not in the log.
     *
     * @return 0 once the child serves, having printed one line with its URL and pid to {@code out}
     * @throws Main.Failure with {@link Server#ALREADY_RUNNING} when a server is running for {@code dataDir} already,
     *                      naming it; with the child's exit code and the log's last lines when it exits before serving;
     *                      or with 1 when it is still starting after {@link #WAIT}
     */
    static int start(Args a, Path dataDir, PrintStream out) throws IOException {
        Path data = dataDir.toAbsolutePath();
        var running = ServerDiscovery.find(data);
        if (running.isPresent()) throw alreadyRunning(running.get());
        Path log = log(ServerDiscovery.hostDir(data));
        Files.writeString(log, "[fornax] " + Instant.now().truncatedTo(ChronoUnit.SECONDS)
                + " fornax server --detach\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND,
                LinkOption.NOFOLLOW_LINKS);
        long from = Files.size(log);

        var pb = new ProcessBuilder(command(a)).redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).redirectErrorStream(true);
        pb.environment().keySet().removeAll(CLEARED);
        pb.environment().put(ServerDiscovery.DATA_DIR_ENV, data.toString());
        String key = a.option("api-key", null);   // in the environment, never on a command line others can read
        if (key != null) pb.environment().put("FORNAX_API_KEY", key);
        Process child = pb.start();
        long pid = child.pid();

        long deadline = System.nanoTime() + WAIT.toNanos();
        while (true) {
            var found = ServerDiscovery.find(data);
            if (found.isPresent() && found.get().pid() == pid) {
                out.println("serving at " + found.get().openAiBase() + " (pid " + pid + "), detached; its log is "
                        + log);
                out.flush();
                return 0;
            }
            if (!child.isAlive()) {
                int code = child.exitValue();
                if (code == Server.ALREADY_RUNNING) {   // another started at the same moment, and holds the lock
                    var other = ServerDiscovery.find(data);
                    if (other.isPresent()) throw alreadyRunning(other.get());
                }
                throw new Main.Failure("the detached server (pid " + pid + ") exited with code " + code
                        + " before serving; the end of its log, " + log + ":\n" + tail(log, from, TAIL_LINES),
                        code == 0 ? 1 : code);
            }
            if (System.nanoTime() - deadline >= 0)
                throw new Main.Failure("the detached server (pid " + pid + ") is still starting after "
                        + WAIT.toMinutes() + " minutes, and goes on: its log is " + log + "; kill " + pid
                        + " stops it");
            try { child.waitFor(POLL.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Main.Failure("interrupted waiting for the detached server (pid " + pid + "); its log is "
                        + log);
            }
        }
    }

    /** The failure for a server running for the data directory already: as the server's own refusal says it. */
    private static Main.Failure alreadyRunning(ServerDiscovery.RunningServer s) {
        return new Main.Failure("a Fornax4j server is already running at " + s.url() + " (pid " + s.pid() + ")",
                Server.ALREADY_RUNNING);
    }

    /**
     * The child's command: {@code nohup}, this JVM's java with its JVM options ({@link #jvmOptions}) and
     * {@link #CHILD_PROPERTY}, its class path and main class, and {@code server} with {@code a}'s options but for
     * {@code --detach}, {@code --api-key} and {@code --data-dir}, which go in the environment.
     */
    static List<String> command(Args a) {
        Path nohup = NOHUP.stream().filter(Files::isExecutable).findFirst()
                .orElseThrow(() -> new Main.Failure("--detach needs nohup, at /usr/bin/nohup or /bin/nohup"));
        List<String> cmd = new ArrayList<>(List.of(nohup.toString(),
                Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        List<String> argv = ProcessHandle.current().info().arguments().map(Arrays::asList).orElse(List.of());
        cmd.addAll(jvmOptions(argv, Main.class.getName()));
        cmd.add("-D" + CHILD_PROPERTY + "=true");
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), Main.class.getName()));
        cmd.addAll(serverArgs(a));
        return cmd;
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

    /** {@code server}, then {@code a}'s options as {@code --name=value} and flags, less what {@link #command} drops. */
    static List<String> serverArgs(Args a) {
        List<String> args = new ArrayList<>(List.of("server"));
        for (String name : new TreeSet<>(a.values().keySet())) {
            if (name.equals("api-key") || name.equals("data-dir")) continue;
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
     * requests. One there already is kept, appended to, and made 0600 if it wasn't; a link, or anything but a file,
     * is refused, as a link could point the log anywhere. A folder anyone else could change is refused first, as the
     * server refuses it for its discovery file ({@link StrictModes#ownFolder}): the child opens the log by its name,
     * so whoever else could write the folder could swap a link in after this check, to have the server's output
     * appended to any file of this user's.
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
        try {
            Files.createFile(log, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        } catch (FileAlreadyExistsException e) {
            if (!Files.isRegularFile(log, LinkOption.NOFOLLOW_LINKS))
                throw new Main.Failure(log + " is there, and isn't a file: move it away to start a detached server");
            var view = Files.getFileAttributeView(log, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (!view.readAttributes().permissions().equals(OWNER_ONLY)) view.setPermissions(OWNER_ONLY);
        }
        return log;
    }

    /** The last {@code lines} lines of {@code log} from the byte {@code from} on: what this start wrote. */
    static String tail(Path log, long from, int lines) {
        try (var f = new RandomAccessFile(log.toFile(), "r")) {
            long start = Math.max(from, f.length() - 64 * 1024);   // enough for the lines, without reading a long log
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
     * log, if it can't, rather than serve tied to its starter.
     */
    static void ownSession() {
        System.clearProperty(CHILD_PROPERTY);   // the server's worker JVMs are given its fornax.* properties
        int sid;
        try {
            var linker = Linker.nativeLinker();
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
