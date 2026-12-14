package org.fornax4j.av;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * What the tests that decode need: this machine's ffmpeg jar on the class path (build.gradle adds it when
 * native/ffmpeg/build.sh has built build/ffmpeg/<platform>), and for the crash and hang tests the shim's test copy in
 * build/ffmpeg/<platform>-test. Without them those tests skip, saying so; with -Pfornax.av.require=true they fail.
 */
final class Natives {
    private Natives() {}

    static void assumeBundled() {
        need(Boolean.getBoolean("fornax.av.bundled"), "no fornax-ffmpeg jar for this machine: build it with native/ffmpeg/build.sh");
    }

    /** The folder of the shim's test copy, beside copies of the libraries. */
    static Path assumeTestNatives() {
        assumeBundled();
        String dir = System.getProperty("fornax.av.testNatives", "");
        need(!dir.isEmpty() && Files.isDirectory(Path.of(dir)), "no test copy of the shim in " + dir + ": build it with native/ffmpeg/build.sh");
        return Path.of(dir);
    }

    private static void need(boolean there, String why) {
        if (!there && Boolean.getBoolean("fornax.av.require")) throw new AssertionError(why);
        assumeTrue(there, why);
    }

    /** A fixture's bytes (src/test/resources/org/fornax4j/av, made by make-fixtures.sh there). */
    static byte[] fixture(String name) {
        try (InputStream in = Natives.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalArgumentException("no fixture " + name);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static boolean linux() { return System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("linux"); }
}
