package org.fornax4j.contract;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.fornax4j.api.Fornax;

/** {@link EmbedderContract} in-process: fornax-llama's provider, through {@code Fornax.open()}. */
@Models("qwen3-embedding-0.6b")
class InProcessEmbedderIT extends EmbedderContract {
    static Fornax fornax;

    @BeforeAll
    static void open() {
        Sides.assumeDownloaded(Sides.EMBEDDING);
        fornax = Sides.inProcess();
    }

    @AfterAll
    static void close() { if (fornax != null) fornax.close(); }

    @Override Fornax fornax() { return fornax; }
}
