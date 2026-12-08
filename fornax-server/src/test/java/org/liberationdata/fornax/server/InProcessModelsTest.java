package org.liberationdata.fornax.server;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.MemoryReader;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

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
            // video too, which runs in-process alone until a server route runs it (#554)
            var uses = java.util.EnumSet.copyOf(ProviderEnginesTest.Fake.CAPABILITIES);
            uses.add(Capability.VIDEO);
            var f = new ProviderEnginesTest.Fake(shared, uses);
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

    /**
     * A video set on disk is listed in-process with VIDEO alone, as a video model, as fornax-sd's provider lists it. In
     * the contract once a Fornax4j Server lists video sets too (#554's second part); until then the server leaves them
     * out ({@code ProviderEngines.hasRoute}), so the remote side has no assertion to share.
     */
    @Test void aVideoSetIsListedInProcess() throws Exception {
        onDisk(VIDEO);
        var listed = fornax.models(Capability.VIDEO);
        assertEquals(List.of(VIDEO), listed.stream().map(ModelInfo::id).toList());
        assertEquals(Set.of(Capability.VIDEO), listed.getFirst().capabilities());
        assertEquals("video", listed.getFirst().kind());
        assertTrue(fornax.models(Capability.CHAT).stream().noneMatch(m -> m.id().equals(VIDEO)));
    }
}
