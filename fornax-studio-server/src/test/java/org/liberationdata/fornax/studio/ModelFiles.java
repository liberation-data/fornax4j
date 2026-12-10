package org.liberationdata.fornax.studio;

import org.liberationdata.fornax.hub.GgufHeaderTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Model files as Studio's tests put them in a Hugging Face cache. Studio lists a {@code .gguf} as a chat model only by
 * what its header says (#715), so a test's chat model is a chat model's header ({@link #chat}), and a file whose header
 * can't be read says that is what it means ({@link #unreadable}).
 */
final class ModelFiles {
    private ModelFiles() {}

    /** A chat model's GGUF header, as llama.cpp's converter writes one: an architecture and a tokenizer, no tensors. */
    private static final byte[] CHAT = GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2");

    /** A chat model's GGUF: its header ({@link #CHAT}). */
    static byte[] chat() { return CHAT.clone(); }

    /** A chat model's GGUF of its header and {@code data} bytes after it, for a test that tells files apart by size. */
    static byte[] chat(int data) { return Arrays.copyOf(CHAT, CHAT.length + data); }

    /** {@code n} bytes that aren't a GGUF: a file whose header can't be read, so no model. */
    static byte[] unreadable(int n) { return new byte[n]; }

    /**
     * Writes {@code content} as {@code repo}'s {@code file} in the cache at {@code cache}, in the snapshot {@code abc},
     * or the commit the catalogue pins for one of its files ({@link CatalogTest#pinned}), as a pull makes it.
     *
     * @return where it is
     */
    static Path put(Path cache, String repo, String file, byte[] content) throws IOException {
        Path p = cache.resolve("models--" + repo.replace("/", "--")).resolve("snapshots")
                .resolve(CatalogTest.pinned(repo, file, "abc")).resolve(file);
        Files.createDirectories(p.getParent());
        return Files.write(p, content);
    }
}
