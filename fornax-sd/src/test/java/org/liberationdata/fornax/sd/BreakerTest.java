package org.liberationdata.fornax.sd;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.ModelFailedException;
import org.liberationdata.fornax.ModelThread;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The Java side of the fornax_sd shim's breaker (#592), with the shim's own calls on null handles for its messages (no
 * model needed, but the native library is: skipped without it). A computation that failed part-way can't be made to
 * happen here, so its status, FORNAX_SD_DEAD, is given by hand.
 */
class BreakerTest {
    /** sd_status_t's SD_STATUS_INVALID_ARGUMENT: the shim's status for a null handle or out. */
    private static final int INVALID_ARGUMENT = 1;

    /** A shim call that fails, so that the thread's last shim message is known: {@code the context is required}. */
    private static int refusedRun() throws Throwable {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment out = a.allocate(ADDRESS);
            return (int) Sd.generate_image.invokeExact(MemorySegment.NULL, MemorySegment.NULL, out);
        }
    }

    @Test
    void theShimIsBoundAndRefusesNullHandles() throws Throwable {
        SdCallbacksTest.requireNatives();
        assertEquals(INVALID_ARGUMENT, refusedRun());
        var e = assertThrows(Sd.SdException.class, () -> Sd.checkShim(INVALID_ARGUMENT, "sd_generate_image"));
        assertEquals("sd_generate_image failed: status " + INVALID_ARGUMENT + ": the context is required",
                e.getMessage(), "with the shim's own message, not sd.cpp's");
        assertEquals(MemorySegment.NULL, (MemorySegment) Sd.ctx_of.invokeExact(MemorySegment.NULL));
        assertEquals(MemorySegment.NULL, (MemorySegment) Sd.upscaler_of.invokeExact(MemorySegment.NULL));
        assertEquals(0, (int) Sd.ctx_free.invokeExact(MemorySegment.NULL), "closing none does nothing");
        assertEquals(0, (int) Sd.upscaler_free.invokeExact(MemorySegment.NULL));
    }

    @Test
    void aDeadRunFailsTheModelWithTheShimsMessageAndKeepsTheFirst() throws Throwable {
        SdCallbacksTest.requireNatives();
        Breaker b = new Breaker();
        b.run(0, "sd_generate_image");
        b.run(INVALID_ARGUMENT, "sd_generate_image");   // the caller's to check: not a failed model
        assertFalse(b.failed());
        assertNull(b.failure());
        refusedRun();
        var e = assertThrows(ModelFailedException.class, () -> b.run(Sd.FORNAX_SD_DEAD, "sd_generate_image"));
        assertEquals("sd_generate_image failed: the context is required", e.getMessage());
        assertTrue(b.failed());
        assertEquals("the context is required", b.failure());
        assertFalse(b.kept(), "failed, but not closed yet");
        assertEquals(INVALID_ARGUMENT, (int) Sd.ctx_create.invokeExact(MemorySegment.NULL, MemorySegment.NULL));
        assertThrows(ModelFailedException.class, () -> b.run(Sd.FORNAX_SD_DEAD, "sd_generate_image"));
        assertEquals("the context is required", b.failure(), "a later refusal keeps what the first said");
        b.closed(0);
        assertFalse(b.kept(), "a close that freed it kept nothing");
    }

    @Test
    void aCloseThatFailedPartWayKeepsTheMemoryAndFailsTheModel() throws Throwable {
        SdCallbacksTest.requireNatives();
        Breaker b = new Breaker();
        refusedRun();
        b.closed(Sd.FORNAX_SD_DEAD);
        assertTrue(b.kept());
        assertTrue(b.failed(), "a model whose close kept its memory has failed as a run's would have");
        assertEquals("the context is required", b.failure());
    }

    /** A failed model is the call's failure before a sink's exception or a cancel, which mustn't hide it. */
    @Test
    void aDeadStatusComesBeforeACancel() {
        SdCallbacksTest.requireNatives();
        Breaker b = new Breaker();
        try (var t = new ModelThread("sd", () -> {}, () -> {}, null)) {
            assertThrows(ModelFailedException.class, () -> t.run(call -> {
                t.cancel();
                assertTrue(call.stopRequested());
                DiffusionModel.checkRun(call, Sd.FORNAX_SD_DEAD, "sd_generate_image", b);
                return null;
            }));
        }
        assertTrue(b.failed());
    }
}
