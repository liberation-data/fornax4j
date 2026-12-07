package org.liberationdata.fornax.llama;

import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.ModelSet.Kind;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongBiFunction;

/**
 * How many chat requests a language model takes at once, and what its KV cache for them costs, for fornax-llama's
 * in-process provider, which Fornax4j Server's chat runs on too: a model counts the same against the budget whether a
 * server or {@code Fornax.open()} loads it.
 */
final class ChatSlots {
    private final int contextSize;
    private final int parallel;
    private final ToLongBiFunction<String, Integer> kvCacheBytes;
    /**
     * Each model with slots' KV cache, by GGUF, its {@link LocalModels#stamp} and slots: read from its header once, not
     * on every request or listing, and again once the file is replaced (pulled again), as its header may differ.
     */
    private final Map<String, Long> kvBytes = new ConcurrentHashMap<>();
    /**
     * Why each file whose header can't be sized ({@link GgufHeaders.Unreadable}) couldn't, by the same key: every
     * listing sizes every chat model on disk, so one such file mustn't be read again each time (a hang in the helper
     * would hold each listing for its time limit), only once it changes.
     */
    private final Map<String, String> unreadable = new ConcurrentHashMap<>();

    /**
     * @param contextSize  each slot's context in tokens
     * @param parallel     the slots a chat model is loaded with ({@code parallel}, 1 for none)
     * @param kvCacheBytes the KV cache's size (GGUF, context tokens): {@code LlamaProvider::kvCacheBytes}, but in tests;
     *                     {@link GgufHeaders.Unreadable} for a file whose header can't be sized
     */
    ChatSlots(int contextSize, int parallel, ToLongBiFunction<String, Integer> kvCacheBytes) {
        this.contextSize = contextSize;
        this.parallel = parallel;
        this.kvCacheBytes = kvCacheBytes;
    }

    /**
     * A model's slots: {@code parallel} for a chat model, except a vision model, whose images a model with slots can't
     * take; 1 for the rest (embeddings run one call at a time).
     */
    int slots(Found f) {
        return f.use() == Capability.CHAT && !(f.set() != null && f.set().kind() == Kind.VISION) ? parallel : 1;
    }

    /**
     * The KV cache a model loaded with {@code slots} slots holds besides its weights, each with {@code contextSize}
     * tokens, worked out from its GGUF's header once a file. 0 for one slot: the pool counts such a model by its files
     * alone, as the server always has. A file that can't be stat'ed isn't kept: its next asking reads it again. A header
     * that can't be sized is kept too, and said again ({@link GgufHeaders.Unreadable}); a failure of the reader isn't.
     *
     * @throws GgufHeaders.Unreadable if the file's header can't be sized
     */
    long kvBytes(Found f, int slots) {
        if (slots <= 1) return 0;
        Path file = f.file("gguf");
        String gguf = file.toString(), stamp = LocalModels.stamp(file);
        if (stamp.isEmpty()) return kvCacheBytes.applyAsLong(gguf, contextSize * slots);
        String key = gguf + "#" + stamp + "#" + slots;
        String why = unreadable.get(key);
        if (why != null) throw new GgufHeaders.Unreadable(why);
        try { return kvBytes.computeIfAbsent(key, k -> kvCacheBytes.applyAsLong(gguf, contextSize * slots)); }
        catch (GgufHeaders.Unreadable e) {
            unreadable.put(key, e.getMessage());
            throw e;
        }
    }
}
