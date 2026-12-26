package org.fornax4j.server;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A server with a plugin reads a chat GGUF's header with the engine's own library, from a real natives jar (#1259):
 * {@link PluginNativesTest}'s case, as the voice plugin met it. The plugin lists the server's models as it starts,
 * which reads the GGUF's header through fornax-llama's library on the plugin's thread; then the server's estimate for
 * that model reads it again. Before the fix the first read didn't find the library, and the estimate (as every load)
 * failed with {@code Could not initialize class org.fornax4j.llama.GgufHeaders$Here}.
 *
 * <p>Needs a fornax-natives jar for this machine, of the native sources this build binds to, named by
 * {@code FORNAX_TEST_NATIVES_JAR}; it is extracted to {@code FORNAX_CACHE_DIR} if set (to reuse an extraction), else
 * a temporary folder. The library's GPU check runs, so a GPU build needs this machine's GPU. Nothing is loaded.
 */
@Models({})
class PluginNativesIT {
    @TempDir Path dir;

    @Test void aChatGgufsHeaderIsReadWithAPluginLoaded() throws Exception {
        String jar = System.getenv("FORNAX_TEST_NATIVES_JAR");
        assumeTrue(jar != null && Files.isRegularFile(Path.of(jar)), "FORNAX_TEST_NATIVES_JAR names no natives jar");
        String cache = System.getenv("FORNAX_CACHE_DIR");
        String out = PluginNativesTest.fork(dir, Path.of(jar), cache == null || cache.isBlank() ? dir.resolve("cache") : null, "gguf");
        assertTrue(out.contains("event models ["), "the plugin didn't list the models:\n" + out);
        assertFalse(out.contains("GgufHeaders"), out);
        assertTrue(out.contains("estimate 200 [{\"context_length\":4096,"), out);
    }
}
