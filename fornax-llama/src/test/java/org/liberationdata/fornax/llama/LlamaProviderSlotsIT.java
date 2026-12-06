package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.internal.SharedState;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The provider over a runtime with {@code parallel} above 1, as a server will run it: a chat model is loaded with its
 * slots, and counted in the pool with their KV cache. Qwen3 0.6B when it's in the Hugging Face cache and the native
 * library is built; skipped otherwise.
 */
class LlamaProviderSlotsIT {
    static final String REPO = "Qwen/Qwen3-0.6B-GGUF", FILE = "Qwen3-0.6B-Q8_0.gguf";

    @Test
    void aChatModelLoadsWithTheRuntimesSlotsAndAnswersCallsAtOnce() throws Exception {
        var p = HfCache.find(REPO, FILE);
        assumeTrue(p.isPresent(), "model not downloaded: " + HfCache.downloadCommand(REPO, FILE));
        Path gguf = p.get();
        var d = LocalRuntime.Settings.defaults();
        var runtime = new LocalRuntime(new LocalRuntime.Settings(d.hub(), d.budgetBytes(), d.idleTimeout(), 2048, 2,
                List.of(), true, d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), s -> {}));
        try (var shared = new SharedState()) {
            shared.put(LocalRuntime.class, runtime);
            try (var provider = new LlamaProvider(shared)) {
                Chat chat = provider.open(gguf.toString()).as(Chat.class);
                var a = chat.chatAsync(List.of(Message.user("Say hello. /no_think")));
                var b = chat.chatAsync(List.of(Message.user("Say goodbye. /no_think")));
                assertFalse(a.get(5, TimeUnit.MINUTES).text().isBlank());
                assertFalse(b.get(5, TimeUnit.MINUTES).text().isBlank());
                var entries = runtime.pool().entries();
                assertEquals(1, entries.size(), "one model, two slots");
                assertEquals(Files.size(gguf) + LlamaModel.kvCacheBytes(gguf.toString(), 2048 * 2),
                        entries.getFirst().sizeBytes(), "its files and its slots' KV cache");
                try (var lease = runtime.pool().<LlamaModel>acquire(entries.getFirst().key(), 0, 2,
                        () -> { throw new AssertionError("loaded already"); })) {
                    assertEquals(2, lease.model().slots(), "loaded with the runtime's slots");
                }
            }
        }
    }
}
