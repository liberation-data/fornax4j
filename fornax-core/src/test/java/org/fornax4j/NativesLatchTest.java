package org.fornax4j;

import org.fornax4j.api.SharedLocations;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The backend a JVM's natives load with is recorded by the first library opened, or a require, and kept; and whether
 * a GPU build ran on the CPU, once it has (#1273): a latch of the test's own, over settings and properties of its own,
 * as the JVM's can't be undone. {@code BundledNativesTest} runs the JVM's in JVMs of their own.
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

    /** The first library opened records the backend the settings name then; a later change of them changes nothing. */
    @Test void theFirstOpenKeepsItsBackend() {
        assertNull(latch.recorded(), "nothing opened");
        backend.set(" Vulkan ");
        assertEquals(new NativesLatch.Choice("vulkan", true), latch.opened(null));
        backend.set("cpu");
        assertEquals(new NativesLatch.Choice("vulkan", true), latch.opened(null), "kept");
        latch.opened("cpu");
        assertEquals("vulkan", latch.recorded().backend(), "named: a jar's backend changes nothing");
        assertEquals(List.of(), set, "an open sets nothing");
    }

    /** A look records nothing; a library opened from a backend's natives jar records that backend. */
    @Test void aLookRecordsNothingAndAJarsLibraryOpenedRecordsItsBackend() {
        assertEquals(new NativesLatch.Choice(null, false), latch.current());
        assertNull(latch.recorded(), "a look records nothing");
        latch.opened("vulkan");
        assertEquals(new NativesLatch.Choice("vulkan", false), latch.recorded());
        assertSame(latch.recorded(), latch.current());
    }

    /** With none named, the backend of the first jar a library was opened from is kept for the rest, once known. */
    @Test void withNoneNamedTheFirstJarsBackendIsKept() {
        assertEquals(new NativesLatch.Choice(null, false), latch.opened(null));
        latch.opened("hip");
        latch.opened("vulkan");
        assertEquals(new NativesLatch.Choice("hip", false), latch.recorded());
        assertDoesNotThrow(() -> latch.require("hip", false, "the config", null, null), "the same");
    }

    /**
     * A require before any library sets fornax.backend and fornax.allowCpu, marks the JVM the shared server's where it
     * has advice, and records the backend and the advice; a later open keeps them. Only what is asked is set.
     */
    @Test void aRequireBeforeAnyLoadSetsAndRecordsTheChoice() {
        backend.set("vulkan");
        var c = latch.require("CPU", true, "the config", "its library-path", "its allow-cpu");
        assertEquals(List.of("fornax.backend=cpu", "fornax.allowCpu=true", SharedLocations.SERVER_PROPERTY + "=true"), set);
        assertEquals(new NativesLatch.Choice("cpu", true), c);
        assertSame(c, latch.opened("vulkan"), "an open after it keeps it");
        assertEquals(new NativesLatch.Advice("its library-path", "its allow-cpu"), latch.advice());
        assertEquals("its library-path\n\nits allow-cpu", NativeLibrary.sharedAdvice(latch.advice()),
                "the advice recorded, not the config read again");

        var other = new NativesLatch(backend::get, allowCpu::get, (k, v) -> set.add(k + "=" + v));
        set.clear();
        other.require(null, null, "the config", null, null);
        assertEquals(List.of(), set, "nothing asked, no advice: nothing set, no mark");
        assertNull(other.recorded(), "no backend asked: nothing recorded, as nothing opened");
        assertNull(other.advice());
    }

    /**
     * A require that asks no backend records none, so a later one that asks a backend, before any library opened, is
     * no refusal: nothing loaded is of another backend, or of none it knows.
     */
    @Test void aRequireOfNoBackendLeavesTheBackendOpen() {
        latch.require(null, true, "the config", "its library-path", "its allow-cpu");
        assertNull(latch.recorded());
        assertDoesNotThrow(() -> latch.require("vulkan", null, "the config", null, null));
        assertEquals(new NativesLatch.Choice("vulkan", true), latch.recorded());
    }

    /**
     * A require that matches what the JVM already opened with is no refusal, and does what one before any library
     * does: sets what it asks, records its advice and marks the JVM the shared server's.
     */
    @Test void aMatchingRequireAfterALoadRecordsItsAdviceAndSetsTheMark() {
        latch.opened("vulkan");
        assertEquals(new NativesLatch.Choice("vulkan", false), latch.require("vulkan", false, "the config",
                "its library-path", "its allow-cpu"));
        assertEquals(List.of("fornax.backend=vulkan", "fornax.allowCpu=false", SharedLocations.SERVER_PROPERTY + "=true"),
                set);
        assertEquals(new NativesLatch.Advice("its library-path", "its allow-cpu"), latch.advice());
    }

    /** Once a backend is recorded, another is refused, naming who asks, and nothing is set. */
    @Test void anotherBackendOnceLatchedIsRefused() {
        backend.set("vulkan");
        latch.opened(null);
        var e = assertThrows(IllegalStateException.class,
                () -> latch.require("cpu", true, "/etc/fornax4j/shared-server.properties", "advice", "advice"));
        assertEquals("This JVM already runs vulkan natives; /etc/fornax4j/shared-server.properties asks for cpu "
                + "natives. Natives load once per JVM: start the server in its own JVM, or set the same backend.",
                e.getMessage());
        assertEquals(List.of(), set, "a refusal sets nothing");
        assertNull(latch.advice());
        assertEquals("vulkan", backend.get(), "unchanged");
    }

    /**
     * allow-cpu false is refused only once a GPU build ran on the CPU: not after a library whose GPU was found, nor on
     * CPU or Metal natives, which never run a GPU build on the CPU; and allow-cpu true never is.
     */
    @Test void allowCpuFalseIsRefusedOnlyAfterAGpuBuildRanOnTheCpu() {
        for (String b : List.of("vulkan", "cpu", "metal")) {
            var l = new NativesLatch(() -> b, () -> true, (k, v) -> set.add(k + "=" + v));
            l.opened(null);   // a GPU found, or no GPU check: runOnCpu never asked
            assertDoesNotThrow(() -> l.require(b, false, "the config", null, null), b);
            assertDoesNotThrow(() -> l.require(null, true, "the config", null, null), b);
            assertDoesNotThrow(() -> l.require(null, false, "the config", null, null), b);
            assertFalse(l.ranOnCpu(), b);
        }

        backend.set("vulkan");
        latch.opened(null);
        allowCpu.set(true);
        assertTrue(latch.runOnCpu(), "allowed: runs");
        assertTrue(latch.ranOnCpu());
        set.clear();
        var e = assertThrows(IllegalStateException.class,
                () -> latch.require("vulkan", false, "the config", "advice", "advice"));
        assertEquals("This JVM already ran a GPU build of its natives on the CPU, as fornax.allowCpu let it; the config "
                + "asks for allow-cpu false. Natives load once per JVM: start the server in its own JVM, or set "
                + "allow-cpu true.", e.getMessage());
        assertEquals(List.of(), set, "a refusal sets nothing");
        assertTrue(allowCpu.get(), "unchanged");
        assertDoesNotThrow(() -> latch.require("vulkan", true, "the config", null, null));
        assertDoesNotThrow(() -> latch.require("vulkan", null, "the config", null, null));
    }

    /** A GPU build that finds no GPU reads the setting then, and only a run it allows is recorded. */
    @Test void aGpuBuildWithNoGpuReadsTheSettingAndRecordsARunOnTheCpu() {
        GpuCheck.decide(GpuCheck.Gpu.VULKAN, "x.so", OptionalInt.of(1), latch::runOnCpu, m -> {}, null);
        assertFalse(latch.ranOnCpu(), "a GPU found: not asked");
        assertThrows(UnsatisfiedLinkError.class,
                () -> GpuCheck.decide(GpuCheck.Gpu.VULKAN, "x.so", OptionalInt.of(0), latch::runOnCpu, m -> {}, null));
        assertFalse(latch.ranOnCpu(), "refused: nothing ran");
        allowCpu.set(true);
        List<String> warnings = new ArrayList<>();
        GpuCheck.decide(GpuCheck.Gpu.VULKAN, "x.so", OptionalInt.of(0), latch::runOnCpu, warnings::add, null);
        assertEquals(1, warnings.size());
        assertTrue(latch.ranOnCpu(), "ran on the CPU");
        allowCpu.set(false);
        assertFalse(latch.runOnCpu(), "the setting as it is now");
        assertTrue(latch.ranOnCpu(), "but it did run: kept");
    }

    /** Natives found by a library path, none named: a backend asked of them can't be known to be theirs, so refused. */
    @Test void aBackendAskedOfNativesOfNoKnownBackendIsRefused() {
        latch.opened(null);
        var e = assertThrows(IllegalStateException.class, () -> latch.require("vulkan", null, "the config", null, null));
        assertTrue(e.getMessage().startsWith("This JVM already runs natives of no backend it knows"), e.getMessage());
        assertDoesNotThrow(() -> latch.require(null, false, "the config", null, null), "no backend asked");
    }

    /** Outside the shared server and its workers, a GPU build's refusal gives the setting's own advice. */
    @Test void noAdviceRecordedNoneGiven() {
        assertNull(System.getProperty(SharedLocations.SERVER_PROPERTY));
        assertNull(NativeLibrary.sharedAdvice(null));
    }
}
