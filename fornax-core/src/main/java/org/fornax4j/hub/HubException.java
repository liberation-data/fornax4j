package org.fornax4j.hub;

import java.io.IOException;

/**
 * A pull that failed for a reason worth telling the user in words: the message says what to do (accept a repo's terms,
 * free some disk), and {@link #reason()} lets an app react to it (Studio can offer a token field on
 * {@link Reason#ACCESS_DENIED}). A dropped connection is retried and resumed before it becomes one of these.
 */
public final class HubException extends IOException {
    private static final long serialVersionUID = 1L;

    public enum Reason {
        /** HTTP 401 or 403: a gated or private repo, and no token, or a token without access. Or a token that can't be sent at all. */
        ACCESS_DENIED,
        /** HTTP 404: no such repo, revision or file. */
        NOT_FOUND,
        /** HTTP 429. */
        RATE_LIMITED,
        /**
         * The downloaded bytes' hash isn't the one the Hub gave, and the partial file was deleted; or the Hub's hash for a
         * file isn't the sha256 its {@link ModelSet.Source} names, and nothing was downloaded.
         */
        CHECKSUM_MISMATCH,
        /** Not enough free disk for what is to be downloaded; nothing was downloaded. */
        DISK_SPACE,
        /**
         * The cache's folder can't be written (read-only, or not its owner's), and a file is missing; nothing was
         * downloaded. A pull of files all in the cache needs no write. Or a pull of a fine-tune couldn't save its set in
         * Fornax4j's own folder ({@link FineTunes}): its files are downloaded, but its reference doesn't name it.
         */
        CACHE_NOT_WRITABLE,
        /**
         * The hub is offline and a file is missing, or the Hub was to be asked: {@code HF_HUB_OFFLINE}, the shared
         * server's {@code offline = true}, or the app's hub built {@code offline(true)}; the message says which.
         */
        OFFLINE,
        /** Any other answer the Hub shouldn't give. */
        PROTOCOL,
        /**
         * The Hub couldn't be reached: a connection refused, a host that doesn't resolve, a timeout, or a TLS handshake
         * that failed. The message names the Hub and how this hub is made offline; the cause is the I/O failure. A
         * download retries a dropped connection before it fails with this.
         */
        UNREACHABLE
    }

    private final Reason reason;
    private final String repo;

    public HubException(Reason reason, String repo, String message) { this(reason, repo, message, null); }

    /** {@link #HubException(Reason, String, String)}, with the failure that caused it. */
    public HubException(Reason reason, String repo, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
        this.repo = repo;
    }

    public Reason reason() { return reason; }

    /** The repo the failure is about, or null when it is about none (the disk, the token). */
    public String repo() { return repo; }
}
