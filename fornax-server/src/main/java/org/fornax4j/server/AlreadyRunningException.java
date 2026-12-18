package org.fornax4j.server;

import java.io.IOException;
import java.net.URI;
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

    AlreadyRunningException(URI url, long pid) {
        super(url == null ? "a Fornax4j server is starting"
                : "a Fornax4j server is already running at " + url + " (pid " + pid + ")");
        this.url = url;
        this.pid = pid;
    }

    /** The URL of the server running, as its discovery file names it; empty for one that is starting. */
    public Optional<URI> url() { return Optional.ofNullable(url); }

    /** Its process; empty for one that is starting. */
    public OptionalLong pid() { return url == null ? OptionalLong.empty() : OptionalLong.of(pid); }
}
