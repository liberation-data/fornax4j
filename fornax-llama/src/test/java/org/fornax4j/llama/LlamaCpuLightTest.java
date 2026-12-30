package org.fornax4j.llama;

import org.fornax4j.hub.ModelSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which llama.cpp loads are CPU-light (#1436): an embedding model's or a reranker's, of a file within the cap. */
class LlamaCpuLightTest {
    @TempDir Path dir;

    /** A file of {@code bytes}, sparse: it takes no disk. */
    private Path file(String name, long bytes) throws IOException {
        Path p = dir.resolve(name);
        try (var f = new RandomAccessFile(p.toFile(), "rw")) { f.setLength(bytes); }
        return p;
    }

    @Test void anEmbeddingModelOrARerankerWithinTheCapIsCpuLight() throws IOException {
        Path small = file("bge-m3-q8_0.gguf", 634_553_760L);
        assertTrue(LlamaModel.cpuLight(LlamaModel.Mode.EMBED, small));
        assertTrue(LlamaModel.cpuLight(LlamaModel.Mode.RERANK, small));
    }

    @Test void anEmbeddingModelOverTheCapIsnt() throws IOException {
        Path big = file("big-embedding.gguf", ModelSet.Kind.CPU_LIGHT_MAX_BYTES + 1);
        assertFalse(LlamaModel.cpuLight(LlamaModel.Mode.EMBED, big));
        assertFalse(LlamaModel.cpuLight(LlamaModel.Mode.RERANK, big));
    }

    @Test void aChatModelIsntAtAnySizeAndAFileNotThereIsnt() throws IOException {
        assertFalse(LlamaModel.cpuLight(LlamaModel.Mode.CHAT, file("tiny-chat.gguf", 25_000_000)));
        assertFalse(LlamaModel.cpuLight(LlamaModel.Mode.EMBED, dir.resolve("gone.gguf")));
    }
}
