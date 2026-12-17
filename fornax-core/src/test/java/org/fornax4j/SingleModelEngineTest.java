package org.fornax4j;

import org.fornax4j.gpu.GpuGate;
import org.fornax4j.gpu.WorkClass;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout.PathElement;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * SingleModelEngine's side of native/fornax_engine.h, which needs no engine: the structs' layout, the output, and the
 * progress callback, through which a run yields the GPU.
 */
class SingleModelEngineTest {
    @Test void theStructsAreLaidOutAsTheContractsCHeaderHasThem() {
        // fornax_engine_input {const float * samples; int64_t frames; int32_t channels; int32_t sample_rate;}
        assertEquals(24, SingleModelEngine.INPUT.byteSize());
        assertEquals(8, SingleModelEngine.INPUT.byteOffset(PathElement.groupElement("frames")));
        assertEquals(16, SingleModelEngine.INPUT.byteOffset(PathElement.groupElement("channels")));
        assertEquals(20, SingleModelEngine.INPUT.byteOffset(PathElement.groupElement("sample_rate")));
        // fornax_engine_output {char * json; float * samples; int64_t frames; int32_t channels; int32_t sample_rate;}
        assertEquals(32, SingleModelEngine.OUTPUT.byteSize());
        assertEquals(8, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("samples")));
        assertEquals(16, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("frames")));
        assertEquals(24, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("channels")));
        assertEquals(28, SingleModelEngine.OUTPUT.byteOffset(PathElement.groupElement("sample_rate")));
    }

    @Test void theCodesAreTheHeadersOwn() {
        assertEquals(1000, SingleModelEngine.CANCELLED);   // FORNAX_ENGINE_CANCELLED
        assertEquals(1001, SingleModelEngine.INVALID);     // FORNAX_ENGINE_INVALID
        assertEquals(1002, SingleModelEngine.DEAD);        // FORNAX_ENGINE_DEAD
    }

    @Test void aModelThatFailedSaysSo() {
        String dead = SingleModelEngine.failure("fornax_demucs", 1002, "a computation in this model failed part-way").getMessage();
        assertTrue(dead.startsWith("the model failed (rc=1002): "), dead);
        assertInstanceOf(ModelFailedException.class, SingleModelEngine.failure("fornax_demucs", 1002, "x"), "which a pool knows");
        String other = SingleModelEngine.failure("fornax_demucs", 7, "internal").getMessage();
        assertEquals("fornax_demucs_run failed (rc=7): internal", other);
        // the engines' own codes below 1000 aren't taken for it: 8 was demucs' own GPU code once
        assertEquals("fornax_x_run failed (rc=8): e", SingleModelEngine.failure("fornax_x", 8, "e").getMessage());
    }

    /**
     * An engine opened with a code for a prompt longer than its LM's context (the song engines' 6, lm_context_full)
     * throws a ContextFullException for it, the request's fault, with the engine's reason, and fornax-api's type of it,
     * as a server's context_length_exceeded is to fornax-api's client; its other codes, and every code of an engine
     * without one, are as before.
     */
    @Test void anEnginesContextFullCodeIsTheRequestsFault() {
        var full = SingleModelEngine.failure("fornax_acestep", 6, "the prompt is longer than the language model's context", 6);
        assertInstanceOf(ContextFullException.class, full);
        assertInstanceOf(org.fornax4j.api.ContextFullException.class, full, "fornax-api's, as a server's 400 is");
        assertInstanceOf(IllegalArgumentException.class, full, "a request refused, as FORNAX_ENGINE_INVALID's");
        assertEquals("the prompt is longer than the language model's context", full.getMessage());
        assertEquals("fornax_acestep_run failed (rc=2): ace_lm_generate failed",
                SingleModelEngine.failure("fornax_acestep", 2, "ace_lm_generate failed", 6).getMessage());
        assertInstanceOf(ModelFailedException.class, SingleModelEngine.failure("fornax_yue2", 1002, "x", 6));
        var none = SingleModelEngine.failure("fornax_demucs", 6, "internal", 0);
        assertEquals(IllegalStateException.class, none.getClass(), "an engine without the code");
    }

    @Test void anOutputsPlanesBecomeStereoAudio() {
        float[] a = {1, 2}, b = {3, 4}, c = {5, 6};
        var out = new SingleModelEngine.Output("{}", new float[][] {a, b, c}, 44100);
        Audio first = out.audio();
        assertArrayEquals(a, first.left());
        assertArrayEquals(b, first.right());
        assertEquals(44100, first.sampleRate());
        Audio last = out.audio(2);   // a plane with none after it is mono: both sides
        assertArrayEquals(c, last.left());
        assertArrayEquals(c, last.right());
        assertNotSame(last.left(), last.right());
        assertThrows(IndexOutOfBoundsException.class, () -> out.audio(3));
        var none = new SingleModelEngine.Output(null, null, 0);
        assertEquals(0, none.planes().length);
        assertThrows(IndexOutOfBoundsException.class, none::audio);
    }

    @Test void aLibraryThatIsntThereIsAnUnsatisfiedLinkError() {
        assertThrows(UnsatisfiedLinkError.class, () -> SingleModelEngine.bind("fornax_no_such_engine", "fornax_no_such_engine"));
    }

    /**
     * An engine's tick (done -1: an LM token, a VAE tile) is the run's checkpoint and nothing more: a batch run parks
     * there, on its model's thread, while live work has the GPU, and the listener hears nothing of it.
     */
    @Test void aTickIsTheRunsCheckpointAlone() throws Exception {
        var heard = new CopyOnWriteArrayList<List<Integer>>();
        GpuGate g = new GpuGate("test", Duration.ZERO, Duration.ZERO);
        try (var m = new ModelThread("song", () -> {}); var batch = g.enter(WorkClass.BATCH, "a song")) {
            m.bindTurn(batch);
            var live = g.enter(WorkClass.LIVE, "a decode");
            var ticked = m.submit(call -> {
                SingleModelEngine.onProgress(new SingleModelEngine.Sink(call, (d, t) -> heard.add(List.of(d, t))), -1, 2,
                        MemorySegment.NULL);
                return Thread.currentThread().getName();
            });
            org.fornax4j.gpu.GpuGateTesting.awaitParked(g);
            live.close();
            assertEquals("fornax-song", ticked.get(5, TimeUnit.SECONDS), "parked on the model's thread, then went on");
            assertEquals(List.of(), heard, "a tick isn't progress a listener hears");
            m.bindTurn(null);
        }
    }

    /**
     * A run on the thread that entered the gate, as a provider makes it (the model's generate, inside the turn it took),
     * parks at a tick too: the turn is bound to the model, whichever thread runs its call.
     */
    @Test void aRunOnTheCallersThreadParksAtATickToo() throws Exception {
        GpuGate g = new GpuGate("test", Duration.ZERO, Duration.ZERO);
        var running = new CompletableFuture<Void>();
        var tick = new CompletableFuture<Void>();
        try (var m = new ModelThread("song", () -> {})) {
            var ran = CompletableFuture.supplyAsync(() -> {
                try (var batch = g.enter(WorkClass.BATCH, "a song")) {
                    m.bindTurn(batch);
                    try {
                        return m.run(call -> {
                            running.complete(null);
                            tick.join();
                            SingleModelEngine.onProgress(new SingleModelEngine.Sink(call, null), -1, 1, MemorySegment.NULL);
                            return Thread.currentThread();
                        });
                    } finally { m.bindTurn(null); }
                }
            }, r -> Thread.ofPlatform().name("caller").start(r));
            running.get(5, TimeUnit.SECONDS);
            try (var live = g.enter(WorkClass.LIVE, "a decode")) {
                tick.complete(null);
                org.fornax4j.gpu.GpuGateTesting.awaitParked(g);
            }
            assertEquals("caller", ran.get(5, TimeUnit.SECONDS).getName(), "parked on the caller's thread, then went on");
            assertEquals(1, g.stats().parks());
        }
    }

    /**
     * A unit done (done >= 0: a pass, a step) is a checkpoint first, then the listener's: it hears of the unit once the
     * run goes on, not while it is parked.
     */
    @Test void aUnitDoneIsTheCheckpointThenTheListeners() throws Exception {
        var heard = new CopyOnWriteArrayList<List<Integer>>();
        GpuGate g = new GpuGate("test", Duration.ZERO, Duration.ZERO);
        try (var m = new ModelThread("stems", () -> {}); var batch = g.enter(WorkClass.BATCH, "stems")) {
            m.bindTurn(batch);
            var live = g.enter(WorkClass.LIVE, "a decode");
            var passed = m.submit(call -> {
                SingleModelEngine.onProgress(new SingleModelEngine.Sink(call, (d, t) -> heard.add(List.of(d, t))), 3, 8,
                        MemorySegment.NULL);
                return true;
            });
            org.fornax4j.gpu.GpuGateTesting.awaitParked(g);
            assertEquals(List.of(), heard, "not while parked");
            live.close();
            assertTrue(passed.get(5, TimeUnit.SECONDS));
            assertEquals(List.of(List.of(3, 8)), heard);
            m.bindTurn(null);
        }
    }

    /**
     * A run cancelled while parked at a unit done goes on to stop at its engine's next poll: the listener hears nothing
     * more of it, not even the unit it was parked at.
     */
    @Test void aRunStoppedWhileParkedTellsTheListenerNothing() throws Exception {
        var heard = new CopyOnWriteArrayList<List<Integer>>();
        GpuGate g = new GpuGate("test", Duration.ZERO, Duration.ZERO);
        try (var m = new ModelThread("stems", () -> {}); var batch = g.enter(WorkClass.BATCH, "stems");
             var live = g.enter(WorkClass.LIVE, "a decode")) {
            m.bindTurn(batch);
            var returned = new CompletableFuture<Boolean>();
            m.submit(call -> {
                SingleModelEngine.onProgress(new SingleModelEngine.Sink(call, (d, t) -> heard.add(List.of(d, t))), 3, 8,
                        MemorySegment.NULL);
                returned.complete(call.stopRequested());
                return null;
            });
            org.fornax4j.gpu.GpuGateTesting.awaitParked(g);
            m.cancel();
            assertTrue(returned.get(5, TimeUnit.SECONDS), "woken by the cancel, while live work still has the GPU");
            assertEquals(List.of(), heard);
            m.bindTurn(null);
        }
    }

    /**
     * A run cancelled while parked has its engine's cancel flag set by the time the tick returns, so the engine's poll,
     * which reads it then, stops the run before its next graph. The cancel wakes the park before it sets the flag, so the
     * checkpoint asks again, which waits for the first cancel to finish.
     */
    @Test void aRunStoppedWhileParkedIsCancelledInItsEngineBeforeTheTickReturns() throws Exception {
        var flag = new AtomicBoolean();
        Runnable slowCancel = () -> {
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            flag.set(true);
        };
        GpuGate g = new GpuGate("test", Duration.ZERO, Duration.ZERO);
        try (var m = new ModelThread("song", () -> {}, slowCancel, () -> flag.set(false));
             var batch = g.enter(WorkClass.BATCH, "a song"); var live = g.enter(WorkClass.LIVE, "a decode")) {
            m.bindTurn(batch);
            var seen = new CompletableFuture<Boolean>();
            m.submit(call -> {
                SingleModelEngine.onProgress(new SingleModelEngine.Sink(call, null), -1, 1, MemorySegment.NULL);
                seen.complete(flag.get());
                return null;
            });
            org.fornax4j.gpu.GpuGateTesting.awaitParked(g);
            m.cancel();
            assertTrue(seen.get(5, TimeUnit.SECONDS), "the engine's flag, read as the tick returns");
            m.bindTurn(null);
        }
    }

    /**
     * On the GPU a run always passes its engine the progress callback, listener or not, as each call of it is the run's
     * yield point; on the CPU only for a listener. The stub works with no listener, for a tick and for a unit done.
     */
    @Test void onTheGpuARunPassesItsCallbackWithNoListener() throws Throwable {
        MethodHandle engineCalls = Linker.nativeLinker().downcallHandle(FunctionDescriptor.ofVoid(JAVA_INT, JAVA_INT, ADDRESS));
        try (var m = new ModelThread("song", () -> {}); var a = Arena.ofShared()) {
            SingleModelEngine.Progress listener = (d, t) -> {};
            boolean[] stubs = m.submit(call -> {
                MemorySegment gpu = SingleModelEngine.progressStub(true, call, null, a);
                try {
                    engineCalls.invokeExact(gpu, -1, 1, MemorySegment.NULL);
                    engineCalls.invokeExact(gpu, 2, 5, MemorySegment.NULL);
                } catch (Throwable t) { throw new AssertionError(t); }
                call.rethrow();   // nothing the stub caught
                return new boolean[] {gpu.equals(MemorySegment.NULL),
                        SingleModelEngine.progressStub(false, call, null, a).equals(MemorySegment.NULL),
                        SingleModelEngine.progressStub(false, call, listener, a).equals(MemorySegment.NULL)};
            }).get(5, TimeUnit.SECONDS);
            assertFalse(stubs[0], "on the GPU with no listener: a stub");
            assertTrue(stubs[1], "on the CPU with no listener: none");
            assertFalse(stubs[2], "on the CPU with a listener: a stub");
        }
    }
}
