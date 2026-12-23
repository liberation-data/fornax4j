package org.fornax4j.studio;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A JVM proxy selector that records each URI it is asked about, and proxies none of them: whether a client of Studio's
 * went through the JVM's selector or talked to a server directly.
 */
final class RecordingProxySelector extends ProxySelector {
    final List<URI> asked = new CopyOnWriteArrayList<>();

    @Override public List<Proxy> select(URI uri) {
        asked.add(uri);
        return List.of(Proxy.NO_PROXY);
    }

    @Override public void connectFailed(URI uri, SocketAddress sa, IOException e) { }

    /**
     * Whether it was asked about {@code port}: by port, as a test's own client of Studio, on another port, asks it too.
     */
    boolean askedAbout(int port) { return asked.stream().anyMatch(u -> u.getPort() == port); }

    /** Runs {@code work} with a new one as the JVM's selector, the one before put back after; returns the new one. */
    static RecordingProxySelector during(Callable<?> work) throws Exception {
        var selector = new RecordingProxySelector();
        var before = ProxySelector.getDefault();
        try {
            ProxySelector.setDefault(selector);
            work.call();
        } finally {
            ProxySelector.setDefault(before);
        }
        return selector;
    }
}
