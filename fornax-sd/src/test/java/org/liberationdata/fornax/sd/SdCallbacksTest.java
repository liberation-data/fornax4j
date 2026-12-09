package org.liberationdata.fornax.sd;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.ModelThread;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

import static java.lang.foreign.MemoryLayout.PathElement.groupElement;
import static java.lang.foreign.ValueLayout.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Sd's log and progress upcalls, invoked directly as stable-diffusion.cpp would (no model needed, but the native
 * library is: skipped without it). A sink that throws must neither escape into native code nor be lost.
 */
class SdCallbacksTest {

    static void requireNatives() {
        // No model runs here, and CI runners have no GPU: don't let Fornax's GPU check refuse the library (and skip these).
        String allowCpu = System.setProperty("fornax.allowCpu", "true");
        try { Class.forName(Sd.class.getName()); }
        catch (Throwable t) { assumeTrue(false, "libstable-diffusion not found: " + t); }
        finally {
            if (allowCpu == null) System.clearProperty("fornax.allowCpu");
            else System.setProperty("fornax.allowCpu", allowCpu);
        }
    }

    /** A context's progress event as stable-diffusion.cpp gives it: a stage, steps done of a total, and its data. */
    static MemorySegment event(String stage, long completed, long total, float stepSeconds) {
        Arena a = Arena.ofAuto();
        MemorySegment e = a.allocate(Sd.GENERATION_PROGRESS);
        e.set(ADDRESS, Sd.GENERATION_PROGRESS.byteOffset(groupElement("stage")), a.allocateFrom(stage));
        e.set(JAVA_LONG, Sd.GENERATION_PROGRESS.byteOffset(groupElement("completed")), completed);
        e.set(JAVA_LONG, Sd.GENERATION_PROGRESS.byteOffset(groupElement("total")), total);
        MemorySegment data = a.allocate(Sd.SAMPLING_PROGRESS);
        data.set(JAVA_INT, Sd.SAMPLING_PROGRESS.byteOffset(groupElement("sample_pass")), 1);
        data.set(JAVA_FLOAT, Sd.SAMPLING_PROGRESS.byteOffset(groupElement("step_seconds")), stepSeconds);
        e.set(ADDRESS, Sd.GENERATION_PROGRESS.byteOffset(groupElement("stage_data")), data);
        return e;
    }

    static MemorySegment step(long completed, long total, float seconds) { return event("sampling", completed, total, seconds); }

    @AfterEach
    void quiet() {
        try {
            Sd.setProgressSink((s, n, t) -> {});
            Sd.setLogSink((l, t) -> {});
        } catch (Throwable ignored) {}
    }

    @Test
    void aThrowingProgressSinkFailsTheCallAndStopsIt() {
        requireNatives();
        var boom = new IllegalStateException("progress sink broke");
        Sd.setProgressSink((step, steps, time) -> { throw boom; });
        List<String> cancels = new ArrayList<>();
        try (var t = new ModelThread("sd", () -> {}, () -> cancels.add("cancel"), null)) {
            var thrown = assertThrows(IllegalStateException.class, () -> t.run(call -> {
                Sd.CALL.set(call);
                try {
                    Sd.onProgress(step(1, 20, 0.5f), MemorySegment.NULL);  // returns normally: nothing escapes
                    assertTrue(call.stopRequested());
                    return null;
                } finally { Sd.CALL.remove(); }
            }));
            assertSame(boom, thrown);
            assertFalse(cancels.isEmpty(), "the engine was asked to stop");
        }
    }

    /** A cancel's moment on the context's lock can make the run it stops give up as busy: that is a cancellation too. */
    @Test
    void aStoppedCallThatFoundItsContextBusyWasCancelled() {
        requireNatives();
        try (var t = new ModelThread("sd", () -> {}, () -> {}, null)) {
            assertThrows(Sd.SdException.class, () -> t.run(call -> {
                DiffusionModel.checkRun(call, Sd.SD_STATUS_BUSY, "generate", new Breaker());   // not stopped: busy is a failure
                return null;
            }));
            var stopped = assertThrows(CancellationException.class, () -> t.run(call -> {
                t.cancel();
                assertTrue(call.stopRequested());
                DiffusionModel.checkRun(call, Sd.SD_STATUS_BUSY, "generate", new Breaker());
                return null;
            }));
            assertEquals("generate was cancelled", stopped.getMessage());
        }
    }

    @Test
    void aThrowingLogSinkFailsTheCall() {
        requireNatives();
        var boom = new IllegalArgumentException("log sink broke");
        Sd.setLogSink((level, text) -> { throw boom; });
        try (var t = new ModelThread("sd", () -> {}); Arena a = Arena.ofConfined()) {
            MemorySegment text = a.allocateFrom("hello\n");
            assertSame(boom, assertThrows(IllegalArgumentException.class, () -> t.run(call -> {
                Sd.CALL.set(call);
                try { Sd.onLog(3, text, MemorySegment.NULL); return null; } finally { Sd.CALL.remove(); }
            })));
        }
    }

    @Test
    void aThrowingSinkOutsideAGenerationIsReportedNotThrown() {
        requireNatives();
        Sd.setProgressSink((step, steps, time) -> { throw new IllegalStateException("nobody to tell"); });
        assertDoesNotThrow(() -> Sd.onProgress(step(1, 2, 0f), MemorySegment.NULL));
    }

    @Test
    void progressReassertsACancelThatCameBeforeTheRunStarted() {
        requireNatives();
        List<String> cancels = new ArrayList<>();
        try (var t = new ModelThread("sd", () -> {}, () -> cancels.add("cancel"), null)) {
            t.run(call -> {
                Sd.CALL.set(call);
                try {
                    call.cancel();                                  // as if sd.cpp ignored it, not yet executing
                    Sd.onProgress(event("loading", 0, 0, 0f), MemorySegment.NULL); // the first event asks again
                    return null;
                } finally { Sd.CALL.remove(); }
            });
        }
        assertEquals(List.of("cancel", "cancel"), cancels);
    }

    @Test
    void aSamplingStepReachesTheSinkAndOtherStagesDont() {
        requireNatives();
        List<String> seen = new ArrayList<>();
        Sd.setProgressSink((step, steps, time) -> seen.add(step + "/" + steps + " " + time));
        Sd.onProgress(event("loading", 3, 9, 0f), MemorySegment.NULL);
        Sd.onProgress(step(0, 20, 0f), MemorySegment.NULL);     // a pass's start: no step done yet
        Sd.onProgress(step(1, 20, 0.5f), MemorySegment.NULL);
        Sd.onProgress(step(20, 20, 0.25f), MemorySegment.NULL);
        assertEquals(List.of("1/20 0.5", "20/20 0.25"), seen);
    }

    /** A run's own sink (generateVideo's onStep) is told each step after the process-wide one, on its thread alone. */
    @Test
    void aRunsOwnSinkIsToldItsStepsOnItsThreadAlone() throws Exception {
        requireNatives();
        List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        Sd.setProgressSink((step, steps, time) -> seen.add("all " + step));
        Sd.STEPS.set((step, steps, time) -> seen.add("own " + step + "/" + steps));
        try {
            Sd.onProgress(step(1, 8, 0.5f), MemorySegment.NULL);
            Thread other = Thread.ofPlatform().start(() -> Sd.onProgress(step(2, 8, 0.5f), MemorySegment.NULL));
            other.join();
        } finally { Sd.STEPS.remove(); }
        Sd.onProgress(step(3, 8, 0.5f), MemorySegment.NULL);
        assertEquals(List.of("all 1", "own 1/8", "all 2", "all 3"), seen);
    }

    @Test
    void anEventWithoutAStageOrItsDataIsSkipped() {
        requireNatives();
        List<String> seen = new ArrayList<>();
        Sd.setProgressSink((step, steps, time) -> seen.add(step + "/" + steps));
        MemorySegment noStage = step(1, 20, 0.5f);
        noStage.set(ADDRESS, Sd.GENERATION_PROGRESS.byteOffset(groupElement("stage")), MemorySegment.NULL);
        MemorySegment noData = step(2, 20, 0.5f);
        noData.set(ADDRESS, Sd.GENERATION_PROGRESS.byteOffset(groupElement("stage_data")), MemorySegment.NULL);
        Sd.onProgress(noStage, MemorySegment.NULL);
        Sd.onProgress(noData, MemorySegment.NULL);
        assertEquals(List.of(), seen);
    }
}
