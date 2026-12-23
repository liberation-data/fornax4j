package org.fornax4j.api.internal;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;

/**
 * The proxy selector of a client that may talk to a server on this machine: a URI whose host is loopback by spelling
 * ({@link #loopback}) goes direct, never through a proxy the JVM is set to use, as nothing on the network lies between
 * and a proxy (a debugging one, say) would only be handed what the request carries. Any other URI goes through the
 * JVM's selector, as a server elsewhere may need a proxy. The choice is made per request, as one client
 * may talk to servers here and elsewhere (Studio's checks of the server set in Settings), and the JVM's selector is
 * read at each request, so one set after the client was made is still followed.
 *
 * <p>Internal: it is public only so Fornax4j's own modules can share it, and may change in any release.
 */
public final class DirectHere extends ProxySelector {
    /** The one selector: it holds nothing of its own. */
    public static final ProxySelector SELECTOR = new DirectHere();

    private static final List<Proxy> DIRECT = List.of(Proxy.NO_PROXY);

    private DirectHere() {}

    /**
     * Whether {@code host}, as a URL spells it, is this machine: {@code localhost}, a {@code 127.x.y.z} literal or
     * {@code [::1]}, case aside. Decided by the spelling alone, with no lookup; null is no host, so not this machine.
     */
    public static boolean loopback(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);   // the whole host matched: not 127.0.0.1.evil.com
        return h.equals("localhost") || h.matches("127(\\.\\d{1,3}){3}") || h.equals("[::1]");
    }

    @Override public List<Proxy> select(URI uri) {
        if (uri == null) throw new IllegalArgumentException("no URI");   // as ProxySelector's contract says
        if (loopback(uri.getHost())) return DIRECT;
        ProxySelector jvm = ProxySelector.getDefault();
        return jvm == null ? DIRECT : jvm.select(uri);
    }

    @Override public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
        if (uri == null || loopback(uri.getHost())) return;
        ProxySelector jvm = ProxySelector.getDefault();
        if (jvm != null) jvm.connectFailed(uri, sa, ioe);
    }
}
