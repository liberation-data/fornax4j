package org.fornax4j;

import org.fornax4j.api.SharedLocations;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The backend and CPU opt-in a JVM's natives load with are recorded by the first load or require and kept (#1273): a
 * latch of the test's own, over settings and properties of its own, as the JVM's can't be undone.
 * {@code BundledNativesTest.aJvmsNativesKeepTheBackendTheyFirstLoadedWith} runs the JVM's in JVMs of their own.
 */
class NativesLatchTest {
    final AtomicReference<String> backend = new AtomicReference<>();
    final AtomicBoolean allowCpu = new AtomicBoolean();
    final List<String> set = new ArrayList<>();
    final NativesLatch latch = new NativesLatch(backend::get, allowCpu::get, (k, v) -> {
        set.add(k + "=" + v);
        if (k.equals(NativesLatch.BACKEND)) backend.set(v);
        if (k.equals(GpuCheck.ALLOW_CPU)) allowCpu.set(Boolean.parseBoolean(v));
    });

    /** The first load records the settings as they are then; a later change of them changes nothing. */
    @Test void theFirstLoadKeepsItsChoice() {
        assertNull(latch.recorded(), "nothing loaded");
        backend.set(" Vulkan ");
        allowCpu.set(true);
        assertEquals(new NativesLatch.Choice("vulkan", true, true, null, null), latch.first());
        backend.set("cpu");
        allowCpu.set(false);
        assertEquals(new NativesLatch.Choice("vulkan", true, true, null, null), latch.first(), "kept");
        latch.chose("cpu");
        assertEquals("vulkan", latch.recorded().backend(), "named: a jar's choice changes nothing");
        assertEquals(List.of(), set, "a load sets nothing");
    }

    /** A look records nothing; a library taken from a backend's natives records the settings with that backend. */
    @Test void onlyALibraryOfABackendRecordsWhenFoundInAJar() {
        allowCpu.set(true);
        assertEquals(new NativesLatch.Choice(null, false, true, null, null), latch.current());
        assertNull(latch.recorded(), "a look records nothing");
        allowCpu.set(false);
        latch.chose("vulkan");
        assertEquals(new NativesLatch.Choice("vulkan", false, false, null, null), latch.recorded());
        assertSame(latch.recorded(), latch.current());
    }

    /** With none named, the backend a natives jar's library came from is kept for the rest, once known. */
    @Test void withNoneNamedTheFirstJarsBackendIsKept() {
        assertEquals(new NativesLatch.Choice(null, false, false, null, null), latch.first());
        latch.chose("hip");
        latch.chose("vulkan");
        assertEquals(new NativesLatch.Choice("hip", false, false, null, null), latch.recorded());
        assertDoesNotThrow(() -> latch.require("hip", false, "the config", null, null), "the same");
    }

    /**
     * A require before any load sets fornax.backend and fornax.allowCpu, once, marks the JVM the shared server's where
     * it has advice, and records them with the advice; a later load keeps them. Only what is asked is set.
     */
    @Test void aRequireBeforeAnyLoadSetsAndRecordsTheChoice() {
        backend.set("vulkan");
        var c = latch.require("CPU", true, "the config", "its library-path", "its allow-cpu");
        assertEquals(List.of("fornax.backend=cpu", "fornax.allowCpu=true", SharedLocations.SERVER_PROPERTY + "=true"), set);
        assertEquals(new NativesLatch.Choice("cpu", true, true, "its library-path", "its allow-cpu"), c);
        assertSame(c, latch.first(), "a load after it keeps it");
        assertEquals("its library-path\n\nits allow-cpu", NativeLibrary.sharedAdvice(c),
                "the advice recorded, not the config read again");

        var other = new NativesLatch(backend::get, allowCpu::get, (k, v) -> set.add(k + "=" + v));
        set.clear();
        other.require(null, null, "the config", null, null);
        assertEquals(List.of(), set, "nothing asked, no advice: nothing set, no mark");
        assertEquals(new NativesLatch.Choice("cpu", true, true, null, null), other.recorded(), "the settings as they are");
    }

    /** Once loaded or required: the same is nothing; another backend, or CPU opt-in, is refused, naming who asks. */
    @Test void anotherChoiceOnceLatchedIsRefused() {
        backend.set("vulkan");
        latch.first();
        assertSame(latch.recorded(), latch.require("vulkan", false, "the config", "advice", "advice"));
        assertSame(latch.recorded(), latch.require(null, null, "the config", "advice", "advice"));
        assertEquals(List.of(), set, "nothing set once latched, no mark");

        var e = assertThrows(IllegalStateException.class,
                () -> latch.require("cpu", null, "/etc/fornax4j/shared-server.properties", null, null));
        assertEquals("This JVM already runs vulkan natives (allow-cpu false); /etc/fornax4j/shared-server.properties "
                + "asks for cpu natives (allow-cpu false). Natives load once per JVM: start the server in its own JVM, "
                + "or set the same backend.", e.getMessage());
        e = assertThrows(IllegalStateException.class, () -> latch.require(null, true, "the config", null, null));
        assertTrue(e.getMessage().endsWith("the config asks for vulkan natives (allow-cpu true). Natives load once per "
                + "JVM: start the server in its own JVM, or set the same backend and allow-cpu."), e.getMessage());
        assertEquals(List.of(), set);
        assertEquals("vulkan", backend.get(), "unchanged");
    }

    /**
     * The CPU opt-in is for a GPU build that finds no GPU: CPU natives, and Metal's, which no GPU check refuses, run the
     * same with it or without, so another asked of them is no reason to refuse. Their backend still is.
     */
    @Test void anotherCpuOptInOfNativesNoGpuCheckRefusesIsTheSame() {
        for (String b : List.of("cpu", "metal")) {
            backend.set(b);
            var l = new NativesLatch(backend::get, allowCpu::get, (k, v) -> set.add(k + "=" + v));
            var c = l.first();
            assertSame(c, l.require(b, true, "the config", "advice", "advice"), b);
            assertSame(c, l.require(null, true, "the config", null, null), b);
            assertThrows(IllegalStateException.class, () -> l.require("vulkan", true, "the config", null, null), b);
        }
        assertEquals(List.of(), set, "nothing set once latched");
    }

    /** Natives found by a library path, none named: a backend asked of them can't be known to be theirs, so refused. */
    @Test void aBackendAskedOfNativesOfNoKnownBackendIsRefused() {
        latch.first();
        var e = assertThrows(IllegalStateException.class, () -> latch.require("vulkan", null, "the config", null, null));
        assertTrue(e.getMessage().startsWith("This JVM already runs natives of no backend it knows"), e.getMessage());
        assertDoesNotThrow(() -> latch.require(null, false, "the config", null, null), "no backend asked");
    }

    /** Outside the shared server and its workers, a GPU build's refusal gives the setting's own advice. */
    @Test void noAdviceRecordedNoneGiven() {
        assertNull(System.getProperty(SharedLocations.SERVER_PROPERTY));
        assertNull(NativeLibrary.sharedAdvice(new NativesLatch.Choice("vulkan", true, false, null, null)));
    }
}
