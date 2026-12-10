package org.liberationdata.fornax.studio;

import java.util.Locale;
import java.util.Set;

/**
 * Whether {@code HF_HUB_OFFLINE} is set, read as {@code FornaxHub} reads it (1, true, yes or on, in any case), so
 * Studio asks the Hub about a model (a lookup, a card's summary) only when a download could be made.
 */
final class HubOffline {
    private HubOffline() {}

    /** Whether the environment says the Hub isn't to be asked. */
    static boolean fromEnvironment() {
        String v = System.getenv("HF_HUB_OFFLINE");
        return v != null && Set.of("1", "true", "yes", "on").contains(v.trim().toLowerCase(Locale.ROOT));
    }
}
