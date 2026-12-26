package org.fornax4j.contract;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.function.ThrowingConsumer;
import org.fornax4j.api.Fornax;

/** {@link ChatContract} in-process: fornax-llama's provider, through {@code Fornax.open()}. */
@Models("qwen3-4b")
class InProcessChatIT extends ChatContract {
    static Fornax fornax;

    @BeforeAll
    static void open() {
        Sides.assumeDownloaded(Sides.CHAT);
        fornax = Sides.inProcess();
    }

    @AfterAll
    static void close() { if (fornax != null) fornax.close(); }

    @Override Fornax fornax() { return fornax; }

    /** A Fornax of its own has a pool of its own, with nothing loaded. */
    @Override void withAColdModel(ThrowingConsumer<Fornax> work) throws Throwable {
        try (Fornax cold = Sides.inProcess()) { work.accept(cold); }
    }
}
