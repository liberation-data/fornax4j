package org.fornax4j.server;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * {@link FornaxServer.Builder#build} with {@link FornaxServer.Builder#discovery} found another server holding its data
 * directory's lock: one running, at {@link #url}, or one still starting, whose discovery file didn't appear within the
 * wait. One data directory means one shared server (#939), so a client joins that one rather than starting its own;
 * {@code fornax server} exits with code 3 for this, a code a program that starts servers can tell apart from a failure.
 */
public final class AlreadyRunningException extends IOException {
    private static final long serialVersionUID = 1L;

    /** The running server's URL, or null for one still starting. */
    private final URI url;
    private final long pid;

    /** One running at {@code url}, as its discovery file names it. */
    AlreadyRunningException(URI url, long pid) {
        super("a Fornax4j server is already running at " + url + " (pid " + pid + ")");
        this.url = url;
        this.pid = pid;
    }

    /**
     * One starting: it holds {@code lock} but wrote no discovery file that answers within {@code waited}. Usually it is
     * still loading; when it isn't, the message says what else it may be and what to do, as nothing else will.
     */
    AlreadyRunningException(Path lock, Duration waited) {
        super("a Fornax4j server is starting: one holds " + lock + " but hasn't written a server.json that answers in "
                + (waited.toSeconds() >= 1 ? waited.toSeconds() + " s" : waited.toMillis() + " ms") + ". If none is starting (a server that hangs as it starts, or this data "
                + "directory shared with another machine of the same host name), start this one with --no-discovery, "
                + "or keep its data in another folder (FORNAX_DATA_DIR or --data-dir)");
        this.url = null;
        this.pid = 0;
    }

    /** The URL of the server running, as its discovery file names it; empty for one that is starting. */
    public Optional<URI> url() { return Optional.ofNullable(url); }

    /** Its process; empty for one that is starting. */
    public OptionalLong pid() { return url == null ? OptionalLong.empty() : OptionalLong.of(pid); }
}
