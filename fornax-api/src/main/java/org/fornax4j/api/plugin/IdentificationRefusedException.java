package org.fornax4j.api.plugin;

import java.util.Objects;

/**
 * What an {@link Identifier} throws to refuse a request with its own answer: a 401 (no credential the identifier
 * takes, or one it doesn't) or a 403 (a caller it knows who may not use this server), a reason the caller is shown, and
 * for a 401 optionally the {@code WWW-Authenticate} challenge that says how to sign in ({@code Bearer realm="acme"}).
 * Any other exception an identifier throws is answered 503 with a generic message, and logged.
 */
public class IdentificationRefusedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** The most characters a reason has. */
    public static final int MAX_REASON = 200;
    /** The most characters a challenge has. */
    public static final int MAX_CHALLENGE = 1000;

    private final int status;
    private final String challenge;

    /** A refusal with no challenge. */
    public IdentificationRefusedException(int status, String reason) { this(status, reason, null); }

    /**
     * @param status    401 or 403
     * @param reason    why, for the caller to read: from 1 to {@value #MAX_REASON} characters on one line. Say what the
     *                  rule is, never what the request held
     * @param challenge the {@code WWW-Authenticate} header's value, up to {@value #MAX_CHALLENGE} printable ASCII
     *                  characters; null for none
     */
    public IdentificationRefusedException(int status, String reason, String challenge) {
        super(checkedReason(reason));
        if (status != 401 && status != 403)
            throw new IllegalArgumentException("an identifier refuses with 401 or 403, not " + status);
        if (challenge != null && (challenge.isBlank() || challenge.length() > MAX_CHALLENGE
                || !challenge.chars().allMatch(c -> c >= 0x20 && c < 0x7f)))
            throw new IllegalArgumentException("a challenge is from 1 to " + MAX_CHALLENGE + " printable ASCII characters");
        this.status = status;
        this.challenge = challenge;
    }

    private static String checkedReason(String reason) {
        Objects.requireNonNull(reason, "reason");
        if (reason.isBlank() || reason.length() > MAX_REASON || reason.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("a refusal's reason is from 1 to " + MAX_REASON + " characters on one line");
        return reason;
    }

    /** 401 or 403. */
    public int status() { return status; }

    /** The {@code WWW-Authenticate} header's value, or null for none. */
    public String challenge() { return challenge; }
}
