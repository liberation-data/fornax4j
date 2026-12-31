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

    /**
     * A split GGUF is sized by all its parts, not only the first, which the load names: two parts of 600 MB are over the
     * cap though each is within it; and a part missing isn't a size known.
     */
    @Test void aSplitEmbeddingModelIsSizedByAllItsParts() throws IOException {
        Path first = file("split-embedding-00001-of-00002.gguf", 600_000_000L);
        file("split-embedding-00002-of-00002.gguf", 600_000_000L);
        assertFalse(LlamaModel.cpuLight(LlamaModel.Mode.EMBED, first));
        Path small = file("small-embedding-00001-of-00002.gguf", 300_000_000L);
        file("small-embedding-00002-of-00002.gguf", 300_000_000L);
        assertTrue(LlamaModel.cpuLight(LlamaModel.Mode.EMBED, small));
        Path partial = file("partial-embedding-00001-of-00002.gguf", 300_000_000L);
        assertFalse(LlamaModel.cpuLight(LlamaModel.Mode.EMBED, partial), "its second part not there");
    }

    @Test void aChatModelIsntAtAnySizeAndAFileNotThereIsnt() throws IOException {
        assertFalse(LlamaModel.cpuLight(LlamaModel.Mode.CHAT, file("tiny-chat.gguf", 25_000_000)));
        assertFalse(LlamaModel.cpuLight(LlamaModel.Mode.EMBED, dir.resolve("gone.gguf")));
    }
}
