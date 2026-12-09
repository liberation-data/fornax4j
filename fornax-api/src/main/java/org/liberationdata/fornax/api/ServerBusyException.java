package org.liberationdata.fornax.api;

import java.time.Duration;

/**
 * A Fornax4j Server has no room for the work now, though the request is fine: its 429. A video asked for while as many
 * wait their turn as may ({@code video_queue_full}), while the clips it keeps take the most they may
 * ({@code video_storage_full}), or while it keeps as many jobs as it may ({@code video_jobs_full}). Send it again after {@link #retryAfter}, when the server says how long to wait.
 *
 * <p>A {@link ServerFailedException}, its {@link #status} 429 and its {@link #code} the server's, so that code catching
 * that still does.
 */
public class ServerBusyException extends ServerFailedException {
    private static final long serialVersionUID = 1L;

    /** The 429's status. */
    public static final int STATUS = 429;

    private final Duration retryAfter;

    /**
     * @param server        the server, as messages show it: never with user info, a query or a fragment
     * @param code          its error's {@code code}, or null where it gave none
     * @param serverMessage its error's {@code message}, as it gave it, or null where it gave none
     * @param retryAfter    how long it said to wait ({@code Retry-After}, in seconds), or null where it didn't say
     */
    public ServerBusyException(String server, String code, String serverMessage, Duration retryAfter) {
        super(server, STATUS, code, serverMessage);
        this.retryAfter = retryAfter;
    }

    /** How long the server said to wait before asking again, or null where it didn't say. */
    public Duration retryAfter() { return retryAfter; }
}
