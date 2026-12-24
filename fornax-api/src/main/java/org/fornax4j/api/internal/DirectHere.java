package org.fornax4j.api.internal;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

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
    /** Any address in 127.0.0.0/8, all of it loopback, each part a byte as written: not 127.999.0.1, nor 127.0.0.01. */
    private static final Pattern V4 = Pattern.compile("127(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");

    /** Set while the JVM's selector is asked on this thread: a selector that wraps this one asks it back, once. */
    private static final ThreadLocal<Boolean> ASKING = ThreadLocal.withInitial(() -> false);

    private DirectHere() {}

    /**
     * Whether {@code host}, as a URL spells it, is this machine: {@code localhost}, a {@code 127.x.y.z} literal or
     * {@code [::1]}, case aside. Decided by the spelling alone, with no lookup, and no other spelling of an address
     * ({@code 127.1}, {@code 2130706433}) taken; null is no host, so not this machine. The one check: fornax-core's
     * {@code Loopback} makes it of a Host header too.
     */
    public static boolean loopback(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);   // the whole host matched: not 127.0.0.1.evil.com
        return h.equals("localhost") || h.equals("[::1]") || V4.matcher(h).matches();
    }

    @Override public List<Proxy> select(URI uri) {
        if (uri == null) throw new IllegalArgumentException("no URI");   // as ProxySelector's contract says
        if (loopback(uri.getHost()) || ASKING.get()) return DIRECT;
        ProxySelector jvm = jvm();
        if (jvm == null) return DIRECT;
        ASKING.set(true);
        try { return jvm.select(uri); }
        finally { ASKING.set(false); }
    }

    @Override public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
        if (uri == null || sa == null || ioe == null)
            throw new IllegalArgumentException("no URI, address or error");   // as ProxySelector's contract says
        if (loopback(uri.getHost()) || ASKING.get()) return;
        ProxySelector jvm = jvm();
        if (jvm == null) return;
        ASKING.set(true);
        try { jvm.connectFailed(uri, sa, ioe); }
        finally { ASKING.set(false); }
    }

    /**
     * The JVM's selector, or null for none: none too when it is this one, which would otherwise ask itself forever. One
     * that wraps this one and asks it back is answered direct by {@link #ASKING}, for the same reason.
     */
    private static ProxySelector jvm() {
        ProxySelector jvm = ProxySelector.getDefault();
        return jvm == SELECTOR ? null : jvm;
    }
}
