package org.fornax4j.api.plugin;

import java.util.Objects;

/**
 * An {@link Identifier}'s refusal of a request: a 401 or a 403, with its reason (1 to {@value #MAX_REASON} characters
 * on one line) and, for a 401, a {@code WWW-Authenticate} challenge if any.
 */
public class IdentificationRefusedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** The longest reason a refusal gives. */
    public static final int MAX_REASON = 200;

    private final int status;
    private final String challenge;

    /** A refusal with {@code status} (401 or 403) and {@code reason}, and no challenge. */
    public IdentificationRefusedException(int status, String reason) { this(status, reason, null); }

    /**
     * A refusal with {@code status} (401 or 403), {@code reason}, and the {@code WWW-Authenticate} {@code challenge} a
     * 401 is sent with (printable ASCII; null for none).
     *
     * @throws IllegalArgumentException for another status, a reason that is blank, too long or has a control character
     *                                  in it, or a challenge that is blank or not printable ASCII
     */
    public IdentificationRefusedException(int status, String reason, String challenge) {
        super(Objects.requireNonNull(reason, "reason"));
        if (status != 401 && status != 403) throw new IllegalArgumentException("a refusal is a 401 or a 403, not " + status);
        if (reason.isBlank() || reason.length() > MAX_REASON || reason.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("a refusal's reason is from 1 to " + MAX_REASON + " characters on one line");
        if (challenge != null && (challenge.isBlank() || !challenge.chars().allMatch(c -> c >= 0x20 && c < 0x7f)))
            throw new IllegalArgumentException("a challenge is printable ASCII");
        this.status = status;
        this.challenge = challenge;
    }

    /** Its reason, as checked when it was made. Final, as {@link #status}, as it is what the caller is told. */
    @Override public final String getMessage() { return super.getMessage(); }

    /** Its status: 401 or 403. Final, as {@link #challenge}, so that what was checked as it was made is what is sent. */
    public final int status() { return status; }

    /** The {@code WWW-Authenticate} challenge to send with a 401, printable ASCII; null for none. */
    public final String challenge() { return challenge; }
}
