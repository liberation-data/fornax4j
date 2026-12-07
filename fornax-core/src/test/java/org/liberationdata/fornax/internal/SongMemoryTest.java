package org.liberationdata.fornax.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.internal.SongMemory.Lm;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The song engines' working-memory terms, and their cache by file. */
class SongMemoryTest {
    @TempDir Path dir;

    static final String QWEN3_4B = "{\"num_hidden_layers\": 36, \"num_key_value_heads\": 8, \"head_dim\": 128, \"hidden_size\": 2560,"
            + " \"intermediate_size\": 9728, \"vocab_size\": 217204, \"rope_theta\": 1000000}";

    @Test void readsTheShapeTheEnginesReadFromTheConfig() {
        assertEquals(new Lm(36, 8, 128, 2560, 9728, 217204), Lm.of(Map.of("acestep.config_json", QWEN3_4B), "acestep.config_json"));
        assertEquals("no acestep.config_json in its header",
                assertThrows(IllegalStateException.class, () -> Lm.of(Map.of(), "acestep.config_json")).getMessage());
        assertEquals("no head_dim in yue2.config_json", assertThrows(IllegalStateException.class,
                () -> Lm.of(Map.of("yue2.config_json", QWEN3_4B.replace("head_dim", "x")), "yue2.config_json")).getMessage());
        assertThrows(IllegalStateException.class, () -> Lm.of(Map.of("c", "not json"), "c"));
        for (String bad : new String[] {"0", "-8", "8.5", "\"8\"", "4294967296"})
            assertThrows(IllegalStateException.class, () -> Lm.of(Map.of("c", QWEN3_4B.replace("\"num_key_value_heads\": 8",
                    "\"num_key_value_heads\": " + bad)), "c"), bad);
    }

    /** The terms, by their engines' own arithmetic. */
    @Test void sizesEachTermAsTheEnginesAllocateIt() {
        Lm lm = new Lm(36, 8, 128, 2560, 9728, 217204);
        assertEquals(2L * 36 * 2 * 128 * 8192 * 8 * 2, SongMemory.kvBytes(lm, 2, 8192), "acestep.cpp's 'Allocated 2 sets x 36 layers'");
        assertEquals(2304L << 20, SongMemory.kvBytes(lm, 2, 8192), "2304 MB, as it logs");
        assertEquals(10L * 4 * (2048 + 3 * 6144), SongMemory.activations(10, 2048, 6144));
        assertEquals(6L * 7 * 2, SongMemory.mask(6, 7));
        long u = 512L * 1920 * 128 * 4;   // the last block's output for a 512-frame tile, 480 MiB
        assertEquals(u * 11 / 2, SongMemory.vaeTile(512, 128));
        assertEquals(30L * 48_000 * 2 * 4 * 3, SongMemory.samples(30));
        assertEquals(750, SongMemory.frames(30));
        assertEquals(25, SongMemory.FRAME_RATE);
    }

    /** Worked out once while the files stay as they are; again when one changes; never kept for a file that's gone. */
    @Test void isWorkedOutOncePerFiles() throws Exception {
        Path a = Files.write(dir.resolve("a.gguf"), new byte[] {1}), b = Files.write(dir.resolve("b.gguf"), new byte[] {2});
        var found = new Found("SONG:x", "x", Capability.SONG, Map.of("dit", a, "vae", b), null);
        var calls = new AtomicInteger();
        var sized = new SongMemory.Sized(files -> { calls.incrementAndGet(); return 42; });
        assertEquals(42, sized.bytes(found));
        assertEquals(42, sized.bytes(found));
        assertEquals(1, calls.get());
        Files.write(b, new byte[] {2, 3});
        Files.setLastModifiedTime(b, FileTime.fromMillis(Files.getLastModifiedTime(b).toMillis() + 2000));
        sized.bytes(found);
        assertEquals(2, calls.get(), "a file changed: read again");
        Files.delete(a);
        sized.bytes(found);
        sized.bytes(found);
        assertEquals(4, calls.get(), "a file that can't be stat'ed isn't kept");
        var failing = new SongMemory.Sized(files -> { calls.incrementAndGet(); throw new IllegalStateException("no header"); });
        var here = new Found("SONG:y", "y", Capability.SONG, Map.of("vae", b), null);
        assertThrows(IllegalStateException.class, () -> failing.bytes(here));
        assertThrows(IllegalStateException.class, () -> failing.bytes(here));
        assertEquals(6, calls.get(), "a failure is thrown again, not kept");
    }
}
