package org.liberationdata.fornax.server;

import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.MemoryReader;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * {@link ModelsContract} in-process, through {@code Fornax.open()}: its one provider ({@link Factory}, the only one its
 * {@link java.util.ServiceLoader} finds, so that the engines' own aren't made over the real Hugging Face cache) runs on
 * a runtime with the contract's settings, which it puts in the {@code Fornax}'s shared state before it is made.
 */
public class InProcessModelsTest extends ModelsContract {
    private static final String SERVICE = "META-INF/services/" + LocalProvider.Factory.class.getName();

    /** The runtime and the test for the next {@code Fornax}'s {@link Factory}: set by {@link #open}. */
    private static volatile LocalRuntime runtime;
    private static volatile InProcessModelsTest test;

    /** The contract's provider, over the runtime {@link #open} made. */
    public static final class Factory implements LocalProvider.Factory {
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, LocalProvider.Shared shared) {
            shared.get(LocalRuntime.class, () -> runtime);
            var f = new ProviderEnginesTest.Fake(shared);
            test.made(f);
            return f;
        }
    }

    /** A class loader whose {@link java.util.ServiceLoader} finds only {@link Factory}: else as its parent. */
    private static final class OnlyFactory extends ClassLoader {
        private final URL services;

        OnlyFactory(ClassLoader parent, URL services) {
            super(parent);
            this.services = services;
        }

        @Override public Enumeration<URL> getResources(String name) throws IOException {
            return name.equals(SERVICE) ? Collections.enumeration(List.of(services)) : super.getResources(name);
        }
    }

    @Override Fornax open(LocalRuntime.Settings settings, MemoryReader machine) throws Exception {
        runtime = new LocalRuntime(settings, machine);
        test = this;
        Path services = dir.resolve("services/" + SERVICE);
        Files.createDirectories(services.getParent());
        Files.writeString(services, Factory.class.getName() + "\n");
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        t.setContextClassLoader(new OnlyFactory(old, services.toUri().toURL()));
        try { return Fornax.open(FornaxConfig.local()); }   // its loader, for its providers on first use
        finally { t.setContextClassLoader(old); }
    }

    @Override LocalModels.Wording wording() { return LocalModels.Wording.IN_PROCESS; }

    @Override void closeSide() {
        if (runtime != null) runtime.close();   // closed with the Fornax already, if its provider was made
        runtime = null;
        test = null;
    }
}
