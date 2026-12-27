package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A model by reference ({@code owner/repo:TAG}) instead of a path. Runs when Qwen3 0.6B (as in LlamaIsolatedIT) is
 * in the Hugging Face cache, so the reference resolves there and nothing is downloaded.
 */
@Models({})   // none but what a method names
class LlamaRefIT {
    static final String REF = LlamaIsolatedIT.REPO + ":Q8_0";

    @Test
    @Models("qwen3-0.6b")
    void loadsByReference() {
        assumeTrue(LlamaIsolatedIT.gguf().isPresent(), "model not downloaded");
        try (var model = new LlamaModel(REF, -1, 2048)) {
            String reply = model.chat(LlamaIsolatedIT.FORNAX, LlamaIsolatedIT.GREEDY.withMaxTokens(32)).text();
            assertTrue(reply.toLowerCase().contains("fornax"), reply);
        }
    }

    @Test
    @Models("qwen3-0.6b")
    void anIsolatedModelByReferenceLoadsTheFileInTheWorker() {
        assumeTrue(LlamaIsolatedIT.gguf().isPresent(), "model not downloaded");
        try (var model = LlamaModel.isolated(REF, null, -1, 2048)) {
            assertTrue(model.isIsolated());
            assertTrue(model.chat(LlamaIsolatedIT.FORNAX, LlamaIsolatedIT.GREEDY.withMaxTokens(32)).text().toLowerCase().contains("fornax"));
        }
    }

    @Test
    void aMissingPathIsntMistakenForAReference() {
        // the engine says the file is missing: without the library, what it says is that the library is (#1262)
        String lib = System.getProperty("fornax.library.path");
        assumeTrue(lib != null && new java.io.File(lib, System.mapLibraryName("fornax_llama")).isFile(),
                "native library not built");
        var e = assertThrows(RuntimeException.class, () -> new LlamaModel("models/not-there.gguf", 0, 512));
        assertFalse(e.getMessage().contains("huggingface"), e.getMessage());
    }

    @Test
    void aUrlIsRefusedWithTheReferenceToUse() {
        var e = assertThrows(IllegalArgumentException.class, () -> new LlamaModel(
                "https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/blob/main/Qwen3-4B-Instruct-2507-Q4_K_M.gguf", 0, 512));
        assertTrue(e.getMessage().contains("use unsloth/Qwen3-4B-Instruct-2507-GGUF:Qwen3-4B-Instruct-2507-Q4_K_M.gguf"),
                e.getMessage());
    }

    @Test
    void anAliasForAnotherEngineIsRefusedBeforeAnyDownload() {
        var e = assertThrows(IllegalArgumentException.class, () -> new LlamaModel("flux2-klein", 0, 512));
        assertTrue(e.getMessage().contains("image model"), e.getMessage());
        var speech = assertThrows(IllegalArgumentException.class, () -> LlamaModel.isolated("kokoro"));
        assertTrue(speech.getMessage().contains("speech model"), speech.getMessage());
    }
}
