package org.fornax4j.demucs;

import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.fornax4j.Audio;
import org.fornax4j.ModelFailedException;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A throw out of a compute, through the Java API: the model fails, its close frees it, and it can be loaded again. Needs a test build of the library (CMAKE_EXTRA and CXX with
 * -DFORNAX_TEST_THROW), which no release is: skipped with any other. On the CPU, so that nothing is ever left running.
 */
@Timeout(300)
@Models("thepatch/htdemucs-GGUF/htdemucs-42M-v1.0-F32.gguf")
class DemucsModelFailedIT {
    private static MethodHandle throwAt;
    private static final Audio MIX = DemucsModelIT.syntheticMix(44100, 2);

    @BeforeEach void theTestBuild() {
        Path lib = Path.of(System.getProperty("fornax.library.path", "none"), System.mapLibraryName("fornax_demucs"));
        assumeTrue(Files.isRegularFile(lib), "no " + lib);
        if (throwAt == null) {
            var f = SymbolLookup.libraryLookup(lib, Arena.global()).find("fornax_demucs_test_throw_at");
            assumeTrue(f.isPresent(), "not a test build");
            throwAt = Linker.nativeLinker().downcallHandle(f.get(), FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT));
        }
        throwAt(0);
        assumeTrue(DemucsModel.Weights.HTDEMUCS.downloaded(), "htdemucs not downloaded");
    }

    private static void throwAt(int n) {
        try { throwAt.invokeExact(n); } catch (Throwable t) { throw new AssertionError(t); }
    }

    private static DemucsModel load() { return new DemucsModel(DemucsModel.Weights.HTDEMUCS.path(), false, 0); }

    @Test void theCallFailsThenEveryOtherAndCloseReturns() {
        try (var other = load()) {
            var m = load();
            float[] before = m.separate(MIX).get("drums").left();
            assertFalse(m.failed());
            throwAt(1);
            assertThrows(ModelFailedException.class, () -> m.separate(MIX));
            assertTrue(m.failed());
            assertThrows(ModelFailedException.class, () -> m.separate(MIX));
            assertArrayEquals(before, other.separate(MIX).get("drums").left(), 1e-4f, "another model in the process is as it was");
            m.close();
            assertFalse(m.keepsMemory(), "its close freed it");
            m.close();
            try (var again = load()) { assertArrayEquals(before, again.separate(MIX).get("drums").left(), 1e-4f, "and it loads again"); }
        }
    }

    @Test void queuedCallsFailToo() {
        try (var m = load()) {
            throwAt(1);
            for (var f : List.of(m.separateAsync(MIX), m.separateAsync(MIX)))
                assertInstanceOf(ModelFailedException.class, assertThrows(CompletionException.class, f::join).getCause());
            assertTrue(m.failed());
        }
    }

    /** A run stopped by cancel() isn't a failure: the model goes on. */
    @Test void aCancelledRunDoesntFailIt() {
        try (var m = load()) {
            assertThrows(CancellationException.class,
                    () -> m.separate(DemucsModelIT.syntheticMix(44100, 20), DemucsModel.Options.DEFAULT, (done, total) -> m.cancel()));
            assertFalse(m.failed());
            assertEquals(MIX.left().length, m.separate(MIX).get("drums").left().length);
        }
    }

    /** A close whose own wait fails (another model lost the device) keeps what it holds, which a pool must count. */
    @Test void aCloseThatFailsKeepsItsMemory() throws Throwable {
        MethodHandle any = Linker.nativeLinker().downcallHandle(SymbolLookup.libraryLookup(Path.of(System.getProperty("fornax.library.path"),
                System.mapLibraryName("fornax_demucs")), Arena.global()).find("fornax_demucs_test_any_at").orElseThrow(), FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT));
        var m = load();
        m.separate(MIX);
        any.invokeExact(1);
        m.close();
        any.invokeExact(0);
        assertTrue(m.keepsMemory());
        assertTrue(m.failed());
    }
}
