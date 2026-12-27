package org.fornax4j.whisper;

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
 * WhisperModel's and SileroVad's bindings when libfornax_whisper can't be found at first (#1262): the classes
 * themselves initialise, each use fails with the lookup's own {@link UnsatisfiedLinkError}, and the next tries again.
 * Once the library can be found, they bind. In a JVM of its own ({@link NativeRetry}); the second half needs the built
 * library.
 */
class NativeRetryTest {
    private static final String LIBRARY = "fornax_whisper";
    private static final List<String> USES = List.of("knowsLanguage", "model", "vad");

    @TempDir Path dir;

    @Test
    void aLibraryNotFoundFailsEachUseWithItsOwnErrorAndIsTriedAgain() throws Exception {
        String out = NativeRetry.run(Child.class, Files.createDirectories(dir.resolve("empty")), LIBRARY, null, file().toString());
        for (String use : USES) NativeRetry.assertFailedAlikeTwice(out, use, LIBRARY);
    }

    @Test
    void onceTheLibraryCanBeFoundTheyBind() throws Exception {
        String libs = NativeRetry.builtLibraries(LIBRARY);
        assumeTrue(libs != null, "native library not built");
        String out = NativeRetry.run(Child.class, Files.createDirectories(dir.resolve("empty")), LIBRARY, libs, file().toString());
        NativeRetry.assertFailedAlikeTwice(out, "knowsLanguage", LIBRARY);
        NativeRetry.assertThenSucceeded(out, "knowsLanguage");
        for (String use : List.of("model", "vad")) {
            // bound now: the engine itself refuses the file, which isn't a model, with its own words
            List<String> said = NativeRetry.said(out, use);
            assertEquals(3, said.size(), out);
            assertFalse(said.get(2).startsWith(UnsatisfiedLinkError.class.getName()), use + ": " + said.get(2));
        }
    }

    /** A file that exists, so it's taken as a path, and isn't a model. */
    private Path file() throws Exception { return Files.writeString(dir.resolve("not-a-model.bin"), "not a model"); }

    static final class Child {
        public static void main(String[] args) {
            NativeRetry.before();
            for (int i = 0; i < 2; i++) uses(args[0]);
            if (NativeRetry.findable()) uses(args[0]);
        }

        private static void uses(String file) {
            attempt("knowsLanguage", () -> WhisperModel.knowsLanguage("en"));
            attempt("model", () -> new WhisperModel(file, WhisperModel.Alignment.NONE, false));
            attempt("vad", () -> new SileroVad(file));
        }
    }
}
