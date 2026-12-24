package org.fornax4j.llama;

import org.fornax4j.NativeRetry;
import org.fornax4j.hub.GgufHeaderTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.fornax4j.NativeRetry.attempt;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * fornax-llama's bindings, when the engine library can't be found at first (#1262): each use fails with the lookup's
 * own {@link UnsatisfiedLinkError}, and so does the next, which tries again rather than finding its holder class
 * failed ({@code NoClassDefFoundError: Could not initialize class}). Once the library can be found, they bind. In a
 * JVM of its own ({@link NativeRetry}); the second half needs the built library.
 */
class NativeRetryTest {
    private static final String LIBRARY = "fornax_llama";
    private static final List<String> USES = List.of("here", "unchecked", "devices", "backendStarted", "mediaMarker");

    @TempDir Path dir;

    @Test
    void aLibraryNotFoundFailsEachUseWithItsOwnErrorAndIsTriedAgain() throws Exception {
        String out = NativeRetry.run(Child.class, empty(), LIBRARY, null, gguf().toString());
        for (String use : USES) NativeRetry.assertFailedAlikeTwice(out, use, LIBRARY);
        // classify's "unreadable, for now" (not kept by a cache): the next read tries the library again
        List<String> classified = NativeRetry.said(out, "classify");
        assertEquals(2, classified.size(), out);
        assertTrue(classified.get(0).startsWith("ok -1 kept=false the engine library can't be loaded: Fornax could not find "
                + System.mapLibraryName(LIBRARY)), classified.get(0));
        assertEquals(classified.get(0), classified.get(1));
    }

    @Test
    void onceTheLibraryCanBeFoundTheyBind() throws Exception {
        String libs = NativeRetry.builtLibraries(LIBRARY);
        assumeTrue(libs != null, "native library not built");
        String out = NativeRetry.run(Child.class, empty(), LIBRARY, libs, gguf().toString());
        for (String use : USES) {
            NativeRetry.assertFailedAlikeTwice(out, use, LIBRARY);
            NativeRetry.assertThenSucceeded(out, use);
        }
        List<String> classified = NativeRetry.said(out, "classify");
        assertEquals(3, classified.size(), out);
        assertTrue(classified.get(2).startsWith("ok ") && !classified.get(2).startsWith("ok -1 "), "read once findable: " + classified.get(2));
    }

    private Path empty() throws Exception { return Files.createDirectories(dir.resolve("empty")); }

    private Path gguf() throws Exception {
        return Files.write(dir.resolve("chat.gguf"), GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
    }

    /** Tries each binding twice where the library can't be found, then once more where it can, if it's been given one. */
    static final class Child {
        public static void main(String[] args) {
            NativeRetry.before();
            Path gguf = Path.of(args[0]);
            for (int i = 0; i < 2; i++) uses(gguf);
            if (NativeRetry.findable()) uses(gguf);
        }

        private static void uses(Path gguf) {
            attempt("here", () -> GgufHeaders.here() != null);
            attempt("unchecked", () -> GgufHeaders.unchecked() != null);
            attempt("devices", () -> Devices.Engine.unchecked() != null);
            attempt("backendStarted", ChatTemplates::backendStarted);
            attempt("mediaMarker", () -> LlamaModel.mediaMarker() != null);
            attempt("classify", () -> {
                var read = ChatTemplates.classify(gguf);
                return read.bits() + " kept=" + read.kept() + " " + read.error();
            });
        }
    }
}
