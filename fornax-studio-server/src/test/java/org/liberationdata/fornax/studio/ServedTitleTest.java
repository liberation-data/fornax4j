package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A served id's readable title, in each form a server lists a model by (fornax-studio#107). */
class ServedTitleTest {
    @Test void aFileByNameIsItsStemWithoutTheRevision() {
        assertEquals("bge-m3-q8_0", ServedTitle.of(
                "ggml-org/bge-m3-Q8_0-GGUF@9eba04c5d75ba5a1595e45de734d36bef4e5cb98:bge-m3-q8_0.gguf"));
        assertEquals("bge-m3-q8_0", ServedTitle.of("ggml-org/bge-m3-Q8_0-GGUF:bge-m3-q8_0.gguf"));
        assertEquals("big-embedder-q4", ServedTitle.of("acme/big-GGUF:sub/big-embedder-q4-00001-of-00002.gguf"),
                "a file in a folder, and a split model's first part, by the model's name");
    }

    @Test void aRepoIsItsNameWithoutItsOwnerAndGgufSuffix() {
        assertEquals("bge-m3-Q8_0", ServedTitle.of("ggml-org/bge-m3-Q8_0-GGUF"));
        assertEquals("Qwen3-Embedding-0.6B", ServedTitle.of("Qwen/Qwen3-Embedding-0.6B-GGUF:Q8_0"), "a quant tag");
        assertEquals("nomic-embed-text-v1.5", ServedTitle.of("nomic-ai/nomic-embed-text-v1.5-GGUF@main:Q4_K_M"));
        assertEquals("all-MiniLM-L6-v2", ServedTitle.of("sentence-transformers/all-MiniLM-L6-v2"), "no suffix to drop");
    }

    @Test void aPlainNameIsItself() {
        assertEquals("bge-m3", ServedTitle.of("bge-m3"));
        assertEquals("some-embedder", ServedTitle.of("some-embedder"));
        assertEquals("bge-m3", ServedTitle.of("bge-m3@9eba04c"), "a revision left out");
    }

    @Test void aHuggingFaceUrlOrHostReadsAsItsReference() {
        assertEquals("bge-m3-q8_0", ServedTitle.of(
                "https://huggingface.co/ggml-org/bge-m3-Q8_0-GGUF/blob/9eba04c/bge-m3-q8_0.gguf"));
        assertEquals("bge-m3-Q8_0", ServedTitle.of("https://huggingface.co/ggml-org/bge-m3-Q8_0-GGUF"));
        assertEquals("bge-m3-Q8_0", ServedTitle.of("hf.co/ggml-org/bge-m3-Q8_0-GGUF:Q8_0"));
        assertEquals("bge-m3-q8_0", ServedTitle.of("hf.co/ggml-org/bge-m3-Q8_0-GGUF:bge-m3-q8_0.gguf"));
    }

    @Test void nothingReadableIsTheIdItself() {
        assertEquals(" ", ServedTitle.of(" "));
        assertEquals(null, ServedTitle.of(null));
    }
}
