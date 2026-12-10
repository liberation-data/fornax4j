package org.liberationdata.fornax.api;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.internal.Hosting;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** A {@code Fornax} over a host's providers ({@link Hosting}): what a server plugin is given. */
class HostingTest {

    @Test void itRunsOnTheHostsProvidersAndNeverClosesThem() {
        SharedState state = new SharedState();
        LocalProvider provider = new FakeProvider.Factory().create(FornaxConfig.local(), state);
        int before = FakeProvider.closed.get();
        Fornax fornax = Hosting.over(List.of(provider));
        assertEquals(List.of("echo"), fornax.models().stream().map(ModelInfo::id).toList());
        assertEquals("hi", fornax.chat("echo").chat(List.of(Message.user("hi"))).text());
        fornax.close();   // the host's: nothing closes
        assertEquals(before, FakeProvider.closed.get());
        assertEquals(List.of("echo"), fornax.models().stream().map(ModelInfo::id).toList(), "still open");

        Chat opened = fornax.chat("echo");
        Hosting.end(fornax);
        assertEquals("hi", opened.chat(List.of(Message.user("hi"))).text(), "opened before: the host cuts it off");
        var e = assertThrows(IllegalStateException.class, fornax::models);
        assertEquals("this Fornax is closed", e.getMessage());
        assertEquals(before, FakeProvider.closed.get(), "ending it leaves the providers to the host");
        state.closeAfter(List.of(provider));
    }

    @Test void onlyAHostedOneIsEndedSo() {
        try (Fornax own = Fornax.open(FornaxConfig.local())) {
            assertThrows(IllegalArgumentException.class, () -> Hosting.end(own));
        }
    }

    /** A plugin's code, run before anything has loaded Fornax, can't give an access of its own and take the providers. */
    @Test void onlyFornaxGivesTheAccess() throws Exception {
        java.net.URL api = Hosting.class.getProtectionDomain().getCodeSource().getLocation();
        try (var fresh = new java.net.URLClassLoader(new java.net.URL[]{api}, ClassLoader.getPlatformClassLoader())) {
            Class<?> hosting = fresh.loadClass(Hosting.class.getName()), access = fresh.loadClass(Hosting.Access.class.getName());
            Object evil = java.lang.reflect.Proxy.newProxyInstance(fresh, new Class<?>[]{access}, (p, m, a) -> null);
            var e = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> hosting.getMethod("install", access).invoke(null, evil));
            assertInstanceOf(IllegalStateException.class, e.getCause());
        }
    }

    @Test void theAccessIsGivenOnce() {
        Hosting.over(List.of());   // Fornax loaded: its access given
        assertThrows(IllegalStateException.class, () -> Hosting.install(new Hosting.Access() {
            @Override public Fornax over(List<? extends LocalProvider> providers) { return null; }

            @Override public void end(Fornax fornax) {}
        }));
    }
}
