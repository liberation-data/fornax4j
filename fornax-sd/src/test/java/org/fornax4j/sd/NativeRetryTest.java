package org.fornax4j.sd;

import org.fornax4j.NativeRetry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.fornax4j.NativeRetry.attempt;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Sd's bindings when libstable-diffusion can't be found at first (#1262): the class itself initialises (its sinks can
 * be set), each use fails with the lookup's own {@link UnsatisfiedLinkError}, and the next tries again. Once the
 * library can be found, they bind. In a JVM of its own ({@link NativeRetry}); the second half needs the built library.
 */
class NativeRetryTest {
    private static final String LIBRARY = "stable-diffusion";
    private static final List<String> USES = List.of("bindings", "onGpu", "upscaler");

    @TempDir Path dir;

    @Test
    void aLibraryNotFoundFailsEachUseWithItsOwnErrorAndIsTriedAgain() throws Exception {
        String out = NativeRetry.run(Child.class, empty(), LIBRARY, null, file().toString());
        assertEquals(List.of("ok", "ok"), NativeRetry.said(out, "sinks"), "Sd itself initialises: " + out);
        for (String use : USES) NativeRetry.assertFailedAlikeTwice(out, use, LIBRARY);
    }

    @Test
    void onceTheLibraryCanBeFoundTheyBind() throws Exception {
        String libs = NativeRetry.builtLibraries(LIBRARY);
        assumeTrue(libs != null, "native library not built");
        String out = NativeRetry.run(Child.class, empty(), LIBRARY, libs, file().toString());
        for (String use : USES) NativeRetry.assertFailedAlikeTwice(out, use, LIBRARY);
        NativeRetry.assertThenSucceeded(out, "bindings");
        NativeRetry.assertThenSucceeded(out, "onGpu");
        List<String> upscaler = NativeRetry.said(out, "upscaler");
        assertEquals(3, upscaler.size(), out);
        // bound now: the engine itself refuses the file, which isn't a model, with its own words
        assertFalse(upscaler.get(2).startsWith(UnsatisfiedLinkError.class.getName()), upscaler.get(2));
        // the log callback, registered as the bindings were made, not as Sd initialised: sd.cpp's lines reach the sink
        List<String> logged = NativeRetry.said(out, "logged");
        assertEquals(List.of("ok 0", "ok 0"), logged.subList(0, 2), out);
        assertFalse(logged.get(2).equals("ok 0"), "the sink got stable-diffusion.cpp's lines once bound: " + out);
    }

    private Path empty() throws Exception { return Files.createDirectories(dir.resolve("empty")); }

    /** A file that exists and isn't a model. */
    private Path file() throws Exception { return Files.writeString(dir.resolve("not-a-model.safetensors"), "not a model"); }

    static final class Child {
        public static void main(String[] args) {
            NativeRetry.before();
            for (int i = 0; i < 2; i++) uses(Path.of(args[0]));
            if (NativeRetry.findable()) uses(Path.of(args[0]));
        }

        private static final AtomicInteger LOGGED = new AtomicInteger();

        private static void uses(Path file) {
            attempt("sinks", () -> {
                Sd.setProgressSink((s, n, t) -> {});
                Sd.setLogSink((level, text) -> LOGGED.incrementAndGet());
                return null;
            });
            attempt("bindings", () -> Sd.n() != null);
            attempt("onGpu", Sd::onGpu);
            attempt("upscaler", () -> new Upscaler(file, 64));
            attempt("logged", LOGGED::get);
        }
    }
}
