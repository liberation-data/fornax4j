package org.fornax4j.api.plugin;

/**
 * What an organisation's access rules ({@link AccessPolicy}) say of an {@link Action}: allowed, or refused with a
 * reason the caller is shown. Make one with {@link #allow()} or {@link #refuse(String)}. The server asks once per
 * request, so a rule changed while a request runs (a stream, say) applies from the next request; and once per call a
 * plugin makes, in {@link PluginContext#onBehalfOf} too, so a long session a plugin runs for a caller sees a rule
 * changed at its next call.
 *
 * @param allowed whether it may go on
 * @param reason  why not, for the caller to read in its 403 ("this model is for the research team"): from 1 to
 *                {@value #MAX_REASON} characters on one line; null when allowed. Say what the rule is, never what
 *                the request held
 */
public record Decision(boolean allowed, String reason) {
    /** The most characters a {@link #reason} has. */
    public static final int MAX_REASON = 200;

    private static final Decision ALLOW = new Decision(true, null);

    public Decision {
        if (allowed && reason != null) throw new IllegalArgumentException("an allowed action has no reason");
        if (!allowed) {
            if (reason == null || reason.isBlank() || reason.length() > MAX_REASON)
                throw new IllegalArgumentException("a refusal's reason is from 1 to " + MAX_REASON + " characters");
            if (reason.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("a refusal's reason is one line, with no control characters");
        }
    }

    /** It may go on. */
    public static Decision allow() { return ALLOW; }

    /** It may not, for this reason, which the caller is shown. */
    public static Decision refuse(String reason) { return new Decision(false, reason); }
}
