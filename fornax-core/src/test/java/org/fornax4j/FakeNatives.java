package org.fornax4j;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * A natives jar for tests, other modules' too: one library for this platform's {@code cpu} backend, with this build's
 * stamp beside it ({@link NativesStamps}), so {@link NativeLibrary#find} takes it from the jar as from a real one.
 * What it holds isn't a library: find it, don't open it.
 */
public final class FakeNatives {
    private FakeNatives() {}

    /** Writes {@code jar} holding library {@code name} ({@link System#mapLibraryName}'s file) as {@code content}. */
    public static Path jar(Path jar, String name, String content) throws IOException {
        String dir = BundledNatives.platform(System.getProperty("os.name"), System.getProperty("os.arch")) + "-cpu";
        var entries = NativesStamps.stamped(Map.of(BundledNatives.ROOT + dir + "/" + System.mapLibraryName(name), content));
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream j = new JarOutputStream(out)) {
            for (var e : entries.entrySet()) {
                j.putNextEntry(new JarEntry(e.getKey()));
                j.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                j.closeEntry();
            }
        }
        return jar;
    }
}
