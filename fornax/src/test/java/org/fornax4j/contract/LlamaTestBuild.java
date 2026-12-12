package org.fornax4j.contract;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * fornax-llama's test hook, as fornax-llama's ModelFailedIT uses it: a test build of the library (CMAKE_EXTRA and CXX
 * with -DFORNAX_TEST_THROW, and CXX with -DFORNAX_GPU_TEST_COUNTER too), which no release is, has
 * {@code fornax_llama_test_throw_at}: the nth compute from then throws, before it starts, as a GPU failing part-way
 * does, so the model fails. One copy of the library in the process, so the hook reaches a server's model in this JVM
 * as well as an in-process one. On the CPU, so that nothing is ever left running.
 */
final class LlamaTestBuild {
    private LlamaTestBuild() {}

    private static MethodHandle throwAt;

    /** Skips the test unless the library is a test build. */
    static synchronized void assumeTestBuild() {
        if (throwAt != null) return;
        Path lib = Path.of(System.getProperty("fornax.library.path", "none"), System.mapLibraryName("fornax_llama"));
        assumeTrue(Files.isRegularFile(lib), "no " + lib);
        var f = SymbolLookup.libraryLookup(lib, Arena.global()).find("fornax_llama_test_throw_at");
        assumeTrue(f.isPresent(), "not a test build of " + lib);
        throwAt = Linker.nativeLinker().downcallHandle(f.get(), FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT));
    }

    /** The nth compute from now throws; 0 for none. */
    static void throwAt(int n) {
        try { throwAt.invokeExact(n); } catch (Throwable t) { throw new AssertionError(t); }
    }
}
