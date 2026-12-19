package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class NativeLibraryNotFoundTest {

    @Test
    void anIntelMacIsToldThereAreNoNativesForIt() {
        String m = NativeLibrary.notFound("fornax_llama", "libfornax_llama.dylib", List.of("/x"), "macos-x86_64");
        assertTrue(m.contains("Apple silicon only, not Intel Macs"), m);
        assertTrue(m.contains("arm64 (aarch64) JDK"), m);
        assertFalse(m.contains("build.sh") || m.contains("fornax.library.path"), m);
        assertFalse(m.contains("fornax-natives-<os>"), m);
    }

    @Test
    void elsewhereItNamesTheNativesDependency() {
        for (String platform : List.of("macos-aarch64", "linux-x86_64", "windows-x86_64")) {
            String m = NativeLibrary.notFound("fornax_llama", "libfornax_llama.so", List.of("/x"), platform);
            assertTrue(m.contains("fornax-natives-<os>-<arch>-<backend>"), m);
            assertTrue(m.contains("-Dfornax.fornax_llama.lib=<file>"), m);
            assertFalse(m.contains("Intel"), m);
        }
    }

    private static void with(String property, String value, Runnable r) {
        String old = System.getProperty(property);
        System.setProperty(property, value);
        try { r.run(); } finally {
            if (old == null) System.clearProperty(property);
            else System.setProperty(property, old);
        }
    }

    @Test
    void aRelativePathIsRefusedEvenIfTheLibraryIsThere(@TempDir Path dir) throws Exception {
        String file = System.mapLibraryName("fornax_test_only");
        Path lib = Files.createFile(dir.toAbsolutePath().resolve(file));
        with("fornax.library.path", dir.toAbsolutePath().toString(), () -> assertEquals(lib, NativeLibrary.locate("fornax_test_only").orElseThrow()));
        Path relative = Path.of("").toAbsolutePath().relativize(dir.toAbsolutePath());
        for (String path : List.of(relative.toString(), ".", "natives", dir.toAbsolutePath() + java.io.File.pathSeparator + "natives"))
            with("fornax.library.path", path, () -> {
                var e = assertThrows(UnsatisfiedLinkError.class, () -> NativeLibrary.locate("fornax_test_only"), path);
                assertTrue(e.getMessage().contains("relative path") && e.getMessage().contains("full path"), e.getMessage());
            });
        with("fornax.fornax_test_only.lib", relative.resolve(file).toString(),
                () -> assertThrows(UnsatisfiedLinkError.class, () -> NativeLibrary.load("fornax_test_only")));
    }

    /** A library the platform's loader does find by its name alone (the JVM's own): it isn't asked. */
    @Test
    void thePlatformsOwnSearchIsNotUsed() {
        assumeTrue(System.getProperty("os.name").contains("Linux"));
        assertDoesNotThrow(() -> java.lang.foreign.SymbolLookup.libraryLookup("libjava.so", java.lang.foreign.Arena.global()));
        var e = assertThrows(UnsatisfiedLinkError.class, () -> NativeLibrary.load("java"));
        assertTrue(e.getMessage().contains("FORNAX_LIBRARY_PATH") && e.getMessage().contains("fornax-natives"), e.getMessage());
        assertFalse(e.getMessage().contains("platform loader"), e.getMessage());
    }
}
