package org.fornax4j;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * No engine library can start a program: ggml's abort ran the gdb or lldb on PATH, attached to the JVM (patch
 * 0007-backtrace-without-a-debugger). Reads the libraries' bytes for the names of the functions that would.
 */
class NoDebuggerTest {
    @Test
    void noEngineImportsExec() throws Exception {
        String dir = System.getProperty("fornax.library.path");
        File[] libs = dir == null ? null : new File(dir).listFiles(f -> f.getName().matches("(lib)?(fornax_.*|stable-diffusion)\\.(so|dylib)"));
        assumeTrue(libs != null && libs.length > 0, "native libraries not built");
        for (File f : libs) {
            String bytes = new String(Files.readAllBytes(f.toPath()), StandardCharsets.ISO_8859_1);
            for (String name : new String[]{"execlp", "execvp", "posix_spawnp", "lldb"})
                assertFalse(bytes.contains(name + "\0"), f.getName() + " imports " + name);
        }
    }
}
