package org.fornax4j.llama;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Crafted GGUF headers, read by the native library. Needs no model. */
class GgufHeaderIT {
    @TempDir Path dir;

    /** A GGUF without tensors, whose one key is general.architecture as a uint32: the engine asserts it's a string. */
    @Test
    void anArchitectureThatIsntAStringDoesntAbort() throws Exception {
        String lib = System.getProperty("fornax.library.path");
        assumeTrue(lib != null && new File(lib, System.mapLibraryName("fornax_llama")).isFile(), "native library not built");
        byte[] key = "general.architecture".getBytes(StandardCharsets.UTF_8);
        ByteBuffer b = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
        b.put("GGUF".getBytes(StandardCharsets.UTF_8)).putInt(3).putLong(0).putLong(1).putLong(key.length).put(key).putInt(4).putInt(7);
        Path f = Files.write(dir.resolve("a.gguf"), b.array());
        // Reading a header needs no GPU, and CI runners have none: don't let Fornax's GPU check refuse the library.
        String allowCpu = System.setProperty("fornax.allowCpu", "true");
        try {
            assertEquals(0, LlamaModel.kvCacheBytes(f.toString(), 4096));
        } finally {
            if (allowCpu == null) System.clearProperty("fornax.allowCpu");
            else System.setProperty("fornax.allowCpu", allowCpu);
        }
    }
}
