package org.fornax4j.api;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Why {@link SharedServer#connect} gave no server: one of the subclasses below, each with what an app needs to tell
 * its user, or this class itself for a server found that wouldn't say its version ({@code GET /v1/info} failed) and
 * for a wait interrupted. An {@link IllegalStateException}, as a server's other failures are
 * ({@link ServerFailedException}): the machine isn't in a state to give a server, and asking again may give one once it
 * is (Fornax4j installed, or a compatible server running).
 *
 * <p>Its message never holds the server's token. Not final, so that one {@code catch} takes every failure to join.
 */
public class SharedServerException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public SharedServerException(String message) { super(message); }

    public SharedServerException(String message, Throwable cause) { super(message, cause); }

    /**
     * No server is running for the data directory, and {@link SharedServer.Options.Builder#start start(false)} said
     * not to start one. A server running but busy, or one starting (the data directory's lock held), is waited for, as
     * with {@code start(true)}, and is a {@link ServerBusy} or {@link StartTimedOut} if it doesn't answer in time.
     */
    public static final class NotRunning extends SharedServerException {
        private static final long serialVersionUID = 1L;

        private final String dataDir;

        public NotRunning(String dataDir) {
            super("no Fornax4j server is running for " + dataDir + ", and start(false) says not to start one");
            this.dataDir = dataDir;
        }

        /** The data directory looked in, as a path. */
        public String dataDir() { return dataDir; }
    }

    /**
     * No server is running, and no Fornax4j launcher was found to start one: none named by
     * {@value SharedServer#SERVER_COMMAND_ENV}, none in an install record (the account's, or on Linux the machine's
     * that a package writes) or where the installer puts it (or one there that others could change, which is refused,
     * saying why), and none named by {@link SharedServer.Options.Builder#serverCommand}.
     * Or one named by either isn't an executable file, which is said rather than passed over.
     */
    public static class NotInstalled extends SharedServerException {
        private static final long serialVersionUID = 1L;

        private final String[] searched;   // an array, as a List isn't Serializable

        public NotInstalled(String message, List<String> searched) {
            super(message);
            this.searched = searched.toArray(String[]::new);
        }

        /**
         * Where it looked for a launcher, in order, as paths: the install record ({@code install.json}) first, when
         * one was looked for, then the launchers, then on Linux the machine's install record.
         */
        public List<String> searched() { return List.of(searched); }
    }

    /**
     * A {@link NotInstalled} where the only install found was an app's that has moved or been removed since it was
     * last opened: its install record names the app's folder ({@code app}), which has gone, or a launcher of the app's
     * that has. The record isn't followed. Opening the app once, where it now is, writes the record again; so an app
     * can say that rather than "Fornax4j isn't installed".
     */
    public static final class InstallMoved extends NotInstalled {
        private static final long serialVersionUID = 1L;

        private final String record, app;

        public InstallMoved(String message, List<String> searched, String record, String app) {
            super(message, searched);
            this.record = record;
            this.app = app;
        }

        /** The install record that names the app, as a path. */
        public String record() { return record; }

        /** Where the app was when it last wrote the record, as a path. */
        public String app() { return app; }
    }

    /**
     * The running server's version isn't in the range asked for ({@link SharedServer.Options.Builder#versions}). It is
     * left running: it is another app's as much as this one's.
     */
    public static final class IncompatibleServer extends SharedServerException {
        private static final long serialVersionUID = 1L;

        private final String found, wanted;
        private final URI url;
        private final long pid;

        public IncompatibleServer(String found, String wanted, URI url, long pid) {
            super("the Fornax4j server running at " + url + " (pid " + pid + ") is version " + found
                    + ", not one of " + wanted + "; stop it (fornax server stop, or kill " + pid
                    + ") for a compatible one to start, or ask for other versions");
            this.found = found;
            this.wanted = wanted;
            this.url = url;
            this.pid = pid;
        }

        /**
         * The version the server says it is: its {@code GET /v1/info}, or its {@code server.json} on a server from
         * before that route.
         */
        public String found() { return found; }

        /** The range that was asked for, as written ({@code [0.4.7,0.5)}). */
        public String wanted() { return wanted; }

        /** The server's URL, without {@code /v1}. */
        public URI url() { return url; }

        /** The server's process. */
        public long pid() { return pid; }
    }

    /**
     * {@code fornax server --detach} didn't start a server: it exited with a code other than 0 (serving), 3 (another
     * runs) or 4 (still starting), or said 0 and no server could then be found, or couldn't be run at all.
     */
    public static final class ServerStartFailed extends SharedServerException {
        private static final long serialVersionUID = 1L;

        private final String launcher;
        private final int exitCode;
        private final String output;

        /**
         * @param launcher the launcher run, as a path
         * @param exitCode its exit code; -1 where it couldn't be run
         * @param output   the last lines it wrote to stderr: the server's reason, and its log's end
         */
        public ServerStartFailed(String message, String launcher, int exitCode, String output) {
            super(message + (output == null || output.isBlank() ? "" : ":\n" + output));
            this.launcher = launcher;
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
        }

        /** The launcher that was run, as a path. */
        public String launcher() { return launcher; }

        /** Its exit code: 1 for a server that exited before serving, 2 for a usage mistake; -1 if it couldn't run. */
        public int exitCode() { return exitCode; }

        /** The last lines it wrote to stderr, empty for none. */
        public String output() { return output; }
    }

    /**
     * A server is running for the data directory, but didn't prove itself within the timeout
     * ({@link SharedServer.Options.Builder#timeout}): its process is alive and it holds the data directory's lock, but
     * it didn't answer discovery's check in time (loading a model, say). No server was started, as none could serve
     * beside it. It is left running, and a later {@link SharedServer#connect} joins it once it answers. Its token was
     * never sent to it, as nothing had proved it was the server.
     */
    public static final class ServerBusy extends SharedServerException {
        private static final long serialVersionUID = 1L;

        private final URI url;
        private final long pid;
        private final Duration timeout;

        public ServerBusy(URI url, long pid, Duration timeout) {
            super("the Fornax4j server running at " + url + " (pid " + pid + ") is busy: it didn't answer within "
                    + Objects.requireNonNull(timeout, "timeout").toMillis() + " ms, and goes on; a later connect "
                    + "joins it once it answers");
            this.url = url;
            this.pid = pid;
            this.timeout = timeout;
        }

        /** The server's URL as its discovery file names it, without {@code /v1}. */
        public URI url() { return url; }

        /** The server's process, as its discovery file names it. */
        public long pid() { return pid; }

        /** The timeout that passed. */
        public Duration timeout() { return timeout; }
    }

    /**
     * The server started isn't serving within the timeout ({@link SharedServer.Options.Builder#timeout}), or one that
     * another start began, which holds the data directory's lock and is named by no {@code server.json} yet. It is left
     * to go on starting, and found by the next {@link SharedServer#connect} once it serves.
     */
    public static final class StartTimedOut extends SharedServerException {
        private static final long serialVersionUID = 1L;

        private final Duration timeout;
        private final String output;

        public StartTimedOut(Duration timeout, String output) {
            super("no Fornax4j server serves after " + Objects.requireNonNull(timeout, "timeout").toMillis()
                    + " ms; one still starting goes on, and a later connect finds it"
                    + (output == null || output.isBlank() ? "" : ":\n" + output));
            this.timeout = timeout;
            this.output = output == null ? "" : output;
        }

        /** The timeout that passed. */
        public Duration timeout() { return timeout; }

        /**
         * The last lines the launcher wrote to stderr (it names the server's pid and log), empty for none; or, where
         * none was run, as another start's server held the lock, a line saying so.
         */
        public String output() { return output; }
    }
}
