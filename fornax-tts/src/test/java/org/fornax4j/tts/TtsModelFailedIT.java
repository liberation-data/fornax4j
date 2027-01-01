package org.fornax4j.tts;

import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.fornax4j.ModelFailedException;
import org.fornax4j.tts.TtsModel.Options;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A throw out of a compute, through the Java API: the model fails, its close frees it, and it can be loaded again. Needs a test build of the library (CMAKE_EXTRA and CXX with
 * -DFORNAX_TEST_THROW), which no release is: skipped with any other. On the CPU, so that nothing is ever left running.
 */
@Timeout(300)
@Models({"ggml-org/tiny-voca-GGUF/tiny-voca-F32.gguf", "ggml-org/tiny-voca-GGUF/mmproj-tiny-voca-F32.gguf"})
class TtsModelFailedIT {
    private static MethodHandle throwAt;
    private static final Options SHORT = Options.DEFAULT.withSeed(1).withMaxFrames(24);

    @BeforeEach void theTestBuild() {
        Path lib = Path.of(System.getProperty("fornax.library.path", "none"), System.mapLibraryName("fornax_tts"));
        assumeTrue(Files.isRegularFile(lib), "no " + lib);
        if (throwAt == null) {
            var f = SymbolLookup.libraryLookup(lib, Arena.global()).find("fornax_tts_test_throw_at");
            assumeTrue(f.isPresent(), "not a test build");
            throwAt = Linker.nativeLinker().downcallHandle(f.get(), FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT));
        }
        throwAt(0);
        assumeTrue(TtsModel.Weights.TINY_VOCA.downloaded(), "tiny-voca not downloaded");
    }

    private static void throwAt(int n) {
        try { throwAt.invokeExact(n); } catch (Throwable t) { throw new AssertionError(t); }
    }

    private static TtsModel load() {
        return new TtsModel(TtsModel.Weights.TINY_VOCA.model(), TtsModel.Weights.TINY_VOCA.mmproj(), 0, 0);
    }

    private static float[] speak(TtsModel m) { return m.speak("Hello there.", null, SHORT, null).left(); }

    @Test void theCallFailsThenEveryOtherAndCloseReturns() {
        try (var other = load()) {
            var m = load();
            float[] before = speak(m);
            assertFalse(m.failed());
            throwAt(1);
            assertThrows(ModelFailedException.class, () -> speak(m));
            assertTrue(m.failed());
            assertThrows(ModelFailedException.class, () -> speak(m));
            assertArrayEquals(before, speak(other), "another model in the process is as it was");
            m.close();
            assertFalse(m.keepsMemory(), "its close freed it");
            m.close();
            try (var again = load()) { assertArrayEquals(before, speak(again), "and it loads again"); }
        }
    }

    private static final String LONG = "It was a bright cold day in April, and the clocks were striking thirteen.";

    /** LFM3-Audio, which streams a chunk a frame on the CPU: the smaller models' audio comes all at the end. */
    @Models("lfm3-audio")
    @Test void aFailureBetweenChunks() {
        var w = TtsModel.Weights.LFM3_AUDIO;
        assumeTrue(w.downloaded(), "lfm3-audio not downloaded");
        try (var m = new TtsModel(w.model(), w.mmproj(), 0, 0)) {
            int[] heard = new int[1];
            assertThrows(ModelFailedException.class, () -> m.speak(LONG, null, Options.DEFAULT.withSeed(1).withMaxFrames(60), a -> {
                if (heard[0]++ == 4) throwAt(1);
            }));
            assertEquals(5, heard[0], "nothing is heard after it");
            assertTrue(m.failed());
        }
    }

    /** A consumer that throws stops the speech, with nothing more computed, and the model is as good as before. */
    @Test void aConsumersExceptionDoesntFailIt() {
        try (var m = load()) {
            assertThrows(IllegalArgumentException.class, () -> m.speak(LONG, null, Options.DEFAULT.withSeed(1), a -> {
                throwAt(1);
                throw new IllegalArgumentException("consumer");
            }));
            assertFalse(m.failed());
            assertThrows(ModelFailedException.class, () -> speak(m), "the throw was still to come: nothing computed after the consumer's");
            assertTrue(m.failed());
        }
    }

    @Test void queuedCallsFailToo() {
        try (var m = load()) {
            throwAt(1);
            var first = m.speakAsync("Hello there.", null, SHORT);
            var second = m.speakAsync("Hello there.", null, SHORT);
            for (var f : java.util.List.of(first, second))
                assertInstanceOf(ModelFailedException.class, assertThrows(CompletionException.class, f::join).getCause());
        }
    }

    /** A close whose own wait fails (another model lost the device) keeps what it holds, which a pool must count. */
    @Test void aCloseThatFailsKeepsItsMemory() throws Throwable {
        MethodHandle any = Linker.nativeLinker().downcallHandle(SymbolLookup.libraryLookup(Path.of(System.getProperty("fornax.library.path"),
                System.mapLibraryName("fornax_tts")), Arena.global()).find("fornax_tts_test_any_at").orElseThrow(), FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT));
        var m = load();
        speak(m);
        any.invokeExact(1);
        m.close();
        any.invokeExact(0);
        assertTrue(m.keepsMemory());
        assertTrue(m.failed());
    }
}
