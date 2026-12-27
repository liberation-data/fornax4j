package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;
import org.fornax4j.api.Capability;

import java.io.File;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real models' templates, read from their GGUFs through the engine library without loading them: Qwen3 calls tools and
 * thinks, TinyLlama (Zephyr's template) does neither, so it calls tools through the generic format. Each is skipped when it isn't in the Hugging Face cache; nothing is
 * downloaded.
 */
class ChatTemplatesIT {
    static final String TINYLLAMA_REPO = "TheBloke/TinyLlama-1.1B-Chat-v1.0-GGUF";
    static final String TINYLLAMA_FILE = "tinyllama-1.1b-chat-v1.0.Q4_K_M.gguf";

    static Path cached(String repo, String file) {
        String lib = System.getProperty("fornax.library.path");
        assumeTrue(lib != null && new File(lib, System.mapLibraryName("fornax_llama")).isFile(), "native library not built");
        var p = HfCache.find(repo, file);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(repo, file));
        return p.get();
    }

    /** The engine's reading of one file, timed: a header and a template, no weights. */
    static ChatTemplates.Read read(String what, Path gguf) {
        long t0 = System.nanoTime();
        ChatTemplates.Read r = ChatTemplates.classify(gguf);
        System.out.printf("%s: %d in %.1f ms%n", what, r.bits(), (System.nanoTime() - t0) / 1e6);
        return r;
    }

    @Test
    @Models("qwen3-0.6b")
    void qwen3CallsToolsAndThinks() {
        Path gguf = cached(LlamaIsolatedIT.REPO, LlamaIsolatedIT.FILE);
        read("qwen3-0.6b (the library's load included)", gguf);
        ChatTemplates.Read r = read("qwen3-0.6b", gguf);
        assertEquals(ChatTemplates.TOOLS_NATIVE | ChatTemplates.THINKING, r.bits(), String.valueOf(r.error()));
        assertEquals(Set.of(Capability.TOOLS, Capability.THINKING), new ChatTemplates(ChatTemplates::classify).traits(gguf));
        new ChatTemplates(ChatTemplates::classify).checkTools("qwen3-0.6b", gguf);
        assertEquals(Set.of(Capability.TOOLS, Capability.THINKING), LlamaModel.templateTraits(gguf), "as Studio's server reads it");
    }

    /** Under fornax.isolation=process the helper process reads them, and reads them the same. */
    @Test
    @Models("qwen3-0.6b")
    void theHelperProcessReadsThemTheSame() {
        Path qwen = cached(LlamaIsolatedIT.REPO, LlamaIsolatedIT.FILE);
        try (var helper = new HeaderReader(HeaderService.class.getName(), java.time.Duration.ofMinutes(1),
                java.time.Duration.ofSeconds(60), org.fornax4j.Worker.Options.DEFAULT)) {
            assertEquals(ChatTemplates.classify(qwen), helper.chatTraits(qwen));
            assertNotEquals(ProcessHandle.current().pid(), helper.pid());
            assertEquals(LlamaModel.kvCacheBytes(qwen.toString(), 4096), helper.kvBytes(qwen.toString(), 4096, 1, true));
            var x = assertThrows(IllegalStateException.class, () -> helper.kvBytes(qwen + ".missing", 4096, 1, true));
            assertNotNull(x.getMessage());
            ChatTemplates.Read missing = helper.chatTraits(Path.of(qwen + ".missing"));
            assertEquals(ChatTemplates.classify(Path.of(qwen + ".missing")).bits(), missing.bits());
        }
    }

    @Test
    @Models("TheBloke/TinyLlama-1.1B-Chat-v1.0-GGUF/tinyllama-1.1b-chat-v1.0.Q4_K_M.gguf")
    void tinyLlamaDoesNeitherSoItsToolsAreGeneric() {
        Path gguf = cached(TINYLLAMA_REPO, TINYLLAMA_FILE);
        ChatTemplates.Read r = read("tinyllama", gguf);
        assertEquals(ChatTemplates.NO_TOOL_FORMAT, r.bits(), String.valueOf(r.error()));
        assertEquals(Set.of(Capability.TOOLS, Capability.GENERIC_TOOLS), ChatTemplates.SHARED.traits(gguf));
        assertTrue(ChatTemplates.SHARED.generic(gguf));
        assertEquals(Set.of(Capability.TOOLS, Capability.GENERIC_TOOLS), LlamaModel.templateTraits(gguf));
        ChatTemplates.SHARED.checkTools("tinyllama", gguf);
    }
}
