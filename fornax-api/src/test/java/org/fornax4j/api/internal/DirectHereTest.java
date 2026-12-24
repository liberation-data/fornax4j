package org.fornax4j.api.internal;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DirectHereTest {
    private static final URI ELSEWHERE = URI.create("http://192.0.2.1:9/");

    /** Runs {@code work} with {@code selector} as the JVM's, the one before put back after. */
    private static void withDefault(ProxySelector selector, Runnable work) {
        var before = ProxySelector.getDefault();
        try {
            ProxySelector.setDefault(selector);
            work.run();
        } finally {
            ProxySelector.setDefault(before);
        }
    }

    /** Made the JVM's own selector, it goes direct to a server elsewhere rather than ask itself forever. */
    @Test void asTheJvmsOwnSelectorItGoesDirectRatherThanAskItself() {
        withDefault(DirectHere.SELECTOR, () -> {
            assertEquals(List.of(Proxy.NO_PROXY), DirectHere.SELECTOR.select(ELSEWHERE));
            DirectHere.SELECTOR.connectFailed(ELSEWHERE, new InetSocketAddress(9), new IOException("refused"));
        });
    }

    /** A JVM selector that wraps this one and asks it back gets one answer, direct, rather than a loop. */
    @Test void aJvmSelectorThatWrapsItAndAsksItBackGetsAnAnswer() {
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        ProxySelector wrapping = new ProxySelector() {
            @Override public List<Proxy> select(URI uri) {
                asked.incrementAndGet();
                return DirectHere.SELECTOR.select(uri);
            }

            @Override public void connectFailed(URI uri, java.net.SocketAddress sa, IOException ioe) {
                DirectHere.SELECTOR.connectFailed(uri, sa, ioe);
            }
        };
        withDefault(wrapping, () -> {
            assertEquals(List.of(Proxy.NO_PROXY), DirectHere.SELECTOR.select(ELSEWHERE));
            assertEquals(1, asked.get());
            DirectHere.SELECTOR.connectFailed(ELSEWHERE, new InetSocketAddress(9), new IOException("refused"));
            assertEquals(List.of(Proxy.NO_PROXY), wrapping.select(ELSEWHERE));   // and asked first, the same
            assertEquals(3, asked.get());   // the JVM's asked again: the guard was let go after each answer
        });
    }

    /** With no JVM selector at all, a server elsewhere is talked to directly: a list, never null. */
    @Test void withNoJvmSelectorItGoesDirect() {
        withDefault(null, () -> assertEquals(List.of(Proxy.NO_PROXY), DirectHere.SELECTOR.select(ELSEWHERE)));
    }

    /** Null arguments are refused as ProxySelector's contract says. */
    @Test void nullArgumentsAreRefused() {
        var sa = new InetSocketAddress(9);
        var e = new IOException("refused");
        assertThrows(IllegalArgumentException.class, () -> DirectHere.SELECTOR.select(null));
        assertThrows(IllegalArgumentException.class, () -> DirectHere.SELECTOR.connectFailed(null, sa, e));
        assertThrows(IllegalArgumentException.class, () -> DirectHere.SELECTOR.connectFailed(ELSEWHERE, null, e));
        assertThrows(IllegalArgumentException.class, () -> DirectHere.SELECTOR.connectFailed(ELSEWHERE, sa, null));
    }
}
