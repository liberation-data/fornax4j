package org.fornax4j.cli;

import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServer.StopResult;
import org.fornax4j.cli.Args.UsageException;

import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * {@code fornax server stop}: stops the running server of a data directory, the shared server's by default, through
 * fornax-api's {@link SharedServer#stop(SharedServer.Options, SharedServer.Stop)} (#1383), at once or, with
 * {@code --when-idle}, once nothing is under way (#1449), for people and scripts. Its exit code says how
 * it went: 0 stopped or none running, 1 not stopped, 2 a usage mistake.
 */
final class ServerStop {
    private ServerStop() {}

    static final Set<String> OPTIONS = Set.of("data-dir", Detach.WAIT_OPTION, "deadline");

    static final Set<String> FLAGS = Set.of("when-idle");

    /** How long {@code --when-idle} waits for the server to be idle unless {@code --deadline} says: an hour. */
    static final Duration IDLE_DEADLINE = Duration.ofMinutes(60);

    /** How long it waits for the server to stop unless {@code --wait} says: {@link SharedServer#DEFAULT_TIMEOUT}. */
    static final Duration WAIT = SharedServer.DEFAULT_TIMEOUT;

    static final String USAGE = """
            usage: fornax server stop [--data-dir DIR] [--wait N] [--when-idle [--deadline MINUTES]]

            Stops the Fornax4j server running for a data directory: the shared server, which this user's apps share,
            unless --data-dir or FORNAX_DATA_DIR names another. It is found as apps find it, by its server.json, and
            once it has proved it holds that file's token, it is asked to stop itself with that token (POST
            /v1/shutdown), the one credential it takes for that. It stops as at Ctrl-C and exits 0, so a login
            service (systemd user unit, launchd agent) sees a clean exit. Apps using it lose their models, and start
            or join a server again at their next request. A server from before this command answers that it predates
            it: stop that one with kill PID.

              --data-dir DIR   the data directory whose server to stop (default FORNAX_DATA_DIR, if set, else the
                               shared server's)
              --wait N         how long to wait for it to stop, in seconds (default %d); with --when-idle, past
                               its deadline
              --when-idle      stop once nothing is under way (no app's call, load, download or clip), taking no
                               new work meanwhile, rather than at once: for a restart that cuts no one off. A
                               server from before this waits for nothing, so it isn't asked, and is left running
              --deadline M     with --when-idle, stop at once after M minutes, idle or not (default %d, at most
                               %d)

            It prints what it did. Exit codes: 0 stopped, or none was running; 1 it wasn't stopped (one too busy to
            prove itself, one from before this command or from before --when-idle, a refusal, its stop cancelled by
            another app, or still running when the wait ended), saying why; 2 a usage mistake."""
            .formatted(WAIT.toSeconds(), IDLE_DEADLINE.toMinutes(), SharedServer.Stop.MAX_DEADLINE.toMinutes());

    static int run(Args a, PrintStream out) { return run(a, SharedServer::stop, out); }

    /** {@link #run(Args, PrintStream)} with what stops the server given: a test's stand-in. */
    static int run(Args a, BiFunction<SharedServer.Options, SharedServer.Stop, StopResult> stop, PrintStream out) {
        if (!a.positional().isEmpty()) throw new UsageException("takes no arguments, not " + a.positional());
        var options = SharedServer.Options.builder().timeout(waitOption(a));
        String dir = a.option("data-dir", null);
        if (dir != null) {
            if (dir.isBlank()) throw new UsageException("--data-dir needs a directory");
            options.dataDir(Path.of(dir));
        }
        SharedServer.Stop how = stopOption(a);
        StopResult r = stop.apply(options.build(), how);
        if (!r.gone()) throw new Main.Failure(r.reason(), 1);
        out.println(r.reason());
        return 0;
    }

    /** {@code --when-idle}, with {@code --deadline}'s minutes ({@link #IDLE_DEADLINE} without it), or now. */
    static SharedServer.Stop stopOption(Args a) {
        String v = a.option("deadline", null);
        if (!a.has("when-idle")) {
            if (v != null) throw new UsageException("--deadline is for --when-idle");
            return SharedServer.Stop.now();
        }
        if (v == null) return SharedServer.Stop.whenIdle(IDLE_DEADLINE);
        long most = SharedServer.Stop.MAX_DEADLINE.toMinutes();
        int minutes;
        try { minutes = Integer.parseInt(v.strip()); }
        catch (NumberFormatException e) {
            throw new UsageException("--deadline must be a whole number of minutes, not " + v);
        }
        if (minutes < 1 || minutes > most)
            throw new UsageException("--deadline must be 1 to " + most + " minutes, not " + v);
        return SharedServer.Stop.whenIdle(Duration.ofMinutes(minutes));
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
