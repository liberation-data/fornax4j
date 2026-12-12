package org.fornax4j.llama;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What the built library holds. Loads nothing. */
class LlamaLibraryTest {
    @Test
    void itHasNoProgramsToRunOnAMediaFile() throws Exception {
        Path lib = Path.of(System.getProperty("fornax.library.path", "."), System.mapLibraryName("fornax_llama"));
        assumeTrue(Files.exists(lib), "not built: " + lib);
        String bytes = new String(Files.readAllBytes(lib), StandardCharsets.ISO_8859_1);
        for (String program : new String[] {"ffprobe", "ffmpeg_open"}) assertFalse(bytes.contains(program), program);
    }
}
