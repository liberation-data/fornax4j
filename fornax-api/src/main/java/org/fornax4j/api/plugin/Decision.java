package org.fornax4j.api.plugin;

/**
 * What an {@link AccessPolicy} decides: allowed, or refused with a reason the caller is told (403).
 *
 * @param reason why it is refused: 1 to {@value #MAX_REASON} characters on one line; null when allowed
 */
public record Decision(boolean allowed, String reason) {
    public static final int MAX_REASON = 200;

    private static final Decision ALLOW = new Decision(true, null);

    public Decision {
        if (allowed && reason != null) throw new IllegalArgumentException("an allowed action has no reason");
        if (!allowed && (reason == null || reason.isBlank() || reason.length() > MAX_REASON
                || reason.chars().anyMatch(Character::isISOControl)))
            throw new IllegalArgumentException("a refusal's reason is from 1 to " + MAX_REASON + " characters on one line");
    }

    public static Decision allow() { return ALLOW; }

    public static Decision refuse(String reason) { return new Decision(false, reason); }
}
