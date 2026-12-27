package org.fornax4j.http;

import org.fornax4j.api.internal.DirectHere;

import java.util.Locale;

/**
 * The Host check shared by fornax-server and fornax-studio-server, and the loopback check of an address they call. A server bound to loopback is still reachable from
 * the web pages open in the user's browser, through DNS rebinding: a page's own name is pointed at 127.0.0.1, and its
 * requests carry that name as their Host. Answering only a Host that is a loopback address (or localhost) refuses them.
 *
 * <p>For Fornax's own servers, not an API for applications: it may change in any release.
 */
public final class Loopback {
    private Loopback() {}

    /** Whether host (a Host header) is localhost, [::1] or a 127.x.y.z address, with the given port; case aside. */
    public static boolean host(String host, int port) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT), suffix = ":" + port;
        if (!h.endsWith(suffix)) return false;
        return name(h.substring(0, h.length() - suffix.length()));
    }

    /**
     * Whether name (a host, without its port) is localhost, [::1] or a 127.x.y.z address, as written; case aside. No
     * name is looked up, and no other spelling of an address ({@code 127.1}, {@code 2130706433}) taken. The check
     * fornax-api's clients make of a server's host ({@link DirectHere#loopback}), so the two never disagree; a literal
     * address can't be rebound.
     */
    public static boolean name(String name) { return DirectHere.loopback(name); }
}
