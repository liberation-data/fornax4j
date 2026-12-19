package org.fornax4j.api.plugin;

import java.util.Objects;

/**
 * An {@link Identifier}'s refusal of a request: a 401 or a 403, with its reason (1 to {@value #MAX_REASON} characters
 * on one line) and, for a 401, a {@code WWW-Authenticate} challenge if any.
 */
public class IdentificationRefusedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public static final int MAX_REASON = 200;

    private final int status;
    private final String challenge;

    public IdentificationRefusedException(int status, String reason) { this(status, reason, null); }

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

    public int status() { return status; }

    public String challenge() { return challenge; }
}
