package org.fornax4j.tts;

import org.fornax4j.NativeRetry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.fornax4j.NativeRetry.attempt;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * TtsModel's bindings when libfornax_tts can't be found at first (#1262): the class itself initialises, a load fails
 * with the lookup's own {@link UnsatisfiedLinkError}, and the next load tries again. Once the library can be found,
 * it binds. In a JVM of its own ({@link NativeRetry}); the second half needs the built library.
 */
class NativeRetryTest {
    private static final String LIBRARY = "fornax_tts";

    @TempDir Path dir;

    @Test
    void aLibraryNotFoundFailsEachLoadWithItsOwnErrorAndIsTriedAgain() throws Exception {
        String out = NativeRetry.run(Child.class, empty(), LIBRARY, null, files());
        NativeRetry.assertFailedAlikeTwice(out, "load", LIBRARY);
    }

    @Test
    void onceTheLibraryCanBeFoundItBinds() throws Exception {
        String libs = NativeRetry.builtLibraries(LIBRARY);
        assumeTrue(libs != null, "native library not built");
        String out = NativeRetry.run(Child.class, empty(), LIBRARY, libs, files());
        NativeRetry.assertFailedAlikeTwice(out, "load", LIBRARY);
        List<String> said = NativeRetry.said(out, "load");
        assertEquals(3, said.size(), out);
        // bound now: the engine itself refuses the files, which aren't a model, with its own words
        assertFalse(said.get(2).startsWith(UnsatisfiedLinkError.class.getName()), said.get(2));
    }

    private Path empty() throws Exception { return Files.createDirectories(dir.resolve("empty")); }

    /** Two files that exist, so they're taken as paths, and aren't a model. */
    private String[] files() throws Exception {
        return new String[] {Files.writeString(dir.resolve("model.gguf"), "not a model").toString(),
                Files.writeString(dir.resolve("mmproj.gguf"), "not a model").toString()};
    }

    static final class Child {
        public static void main(String[] args) {
            NativeRetry.before();
            for (int i = 0; i < 2; i++) attempt("load", () -> new TtsModel(args[0], args[1], 0, 0));
            if (NativeRetry.findable()) attempt("load", () -> new TtsModel(args[0], args[1], 0, 0));
        }
    }
}
