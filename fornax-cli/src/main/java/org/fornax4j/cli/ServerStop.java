package org.fornax4j.cli;

import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.cli.Args.UsageException;

import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.function.Function;

/**
 * {@code fornax server stop}: stops the running server of a data directory, the shared server's by default, through
 * fornax-api's {@link SharedServer#stop(SharedServer.Options)} (#1383), for people and scripts. Its exit code says how
 * it went: 0 stopped or none running, 1 not stopped, 2 a usage mistake.
 */
final class ServerStop {
    private ServerStop() {}

    static final Set<String> OPTIONS = Set.of("data-dir", Detach.WAIT_OPTION);

    /** How long it waits for the server to stop unless {@code --wait} says: {@link SharedServer#DEFAULT_TIMEOUT}. */
    static final Duration WAIT = SharedServer.DEFAULT_TIMEOUT;

    static final String USAGE = """
            usage: fornax server stop [--data-dir DIR] [--wait N]

            Stops the Fornax4j server running for a data directory: the shared server, which this user's apps share,
            unless --data-dir or FORNAX_DATA_DIR names another. It is found as apps find it, by its server.json, and
            stopped only once it has proved it holds that file's token and its pid is shown to own the socket it
            answered on: a pid that can't be tied to the server is left alone. One running under its user unit
            (systemd) or launchd agent is stopped through it, so it isn't started again at once; any other is sent
            SIGTERM, and stops as at Ctrl-C. Apps using it lose their models, and start or join a server again at their
            next request. Linux and macOS.

              --data-dir DIR   the data directory whose server to stop (default FORNAX_DATA_DIR, if set, else the
                               shared server's)
              --wait N         how long to wait for it to stop, in seconds (default %d)

            It prints what it did. Exit codes: 0 stopped, or none was running; 1 it wasn't stopped (one too busy to
            prove itself, a pid not shown to own its socket, or still running when the wait ended), saying why; 2 a
            usage mistake."""
            .formatted(WAIT.toSeconds());

    static int run(Args a, PrintStream out) { return run(a, SharedServer::stop, out); }

    /** {@link #run(Args, PrintStream)} with what stops the server given: a test's stand-in. */
    static int run(Args a, Function<SharedServer.Options, StopResult> stop, PrintStream out) {
        if (!a.positional().isEmpty()) throw new UsageException("takes no arguments, not " + a.positional());
        var options = SharedServer.Options.builder().timeout(waitOption(a));
        String dir = a.option("data-dir", null);
        if (dir != null) {
            if (dir.isBlank()) throw new UsageException("--data-dir needs a directory");
            options.dataDir(Path.of(dir));
        }
        StopResult r = stop.apply(options.build());
        if (r.outcome() == StopResult.Outcome.COULD_NOT_STOP) throw new Main.Failure(r.reason(), 1);
        out.println(r.reason());
        return 0;
    }

    /** {@code --wait}'s seconds, {@link #WAIT} without it. */
    static Duration waitOption(Args a) {
        String v = a.option(Detach.WAIT_OPTION, null);
        if (v == null) return WAIT;
        int seconds;
        try { seconds = Integer.parseInt(v.strip()); }
        catch (NumberFormatException e) {
            throw new UsageException("--wait must be a whole number of seconds, not " + v);
        }
        if (seconds < 1 || seconds > 86_400) throw new UsageException("--wait must be 1 to 86400 seconds, not " + v);
        return Duration.ofSeconds(seconds);
    }
}
