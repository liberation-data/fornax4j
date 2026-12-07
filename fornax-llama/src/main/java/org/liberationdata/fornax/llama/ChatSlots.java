package org.liberationdata.fornax.llama;

import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.LocalRuntime;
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
    private final int parallel;
    private final ToLongBiFunction<String, Integer> kvCacheBytes;
    /**
     * Each model's KV cache, by GGUF, its {@link LocalModels#stamp}, slots and context: read from its header once, not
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
     * @param parallel     the slots a chat model is loaded with ({@code parallel}, 1 for none)
     * @param kvCacheBytes the KV cache's size (GGUF, context tokens): {@code LlamaProvider::kvCacheBytes}, but in tests;
     *                     {@link GgufHeaders.Unreadable} for a file whose header can't be sized
     */
    ChatSlots(int parallel, ToLongBiFunction<String, Integer> kvCacheBytes) {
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
     * The KV cache a model loaded with {@code slots} slots holds besides its weights, each with {@code context}'s
     * tokens, worked out from its GGUF's header once a file and size. 0 for one slot at the default context: the pool
     * counts such a model by its files alone, as the server always has, so that a listing of models on one slot reads no
     * header through the engine's library. A context chosen for the load (a size asked for, or a pin's) is counted
     * whatever the slots, as the caller who chose it is told what it costs, and a larger one may not fit. 0 too for a
     * context of no known size (the model's own, its header not saying). Each slot's context is counted rounded up to a
     * multiple of 256 tokens, as llama.cpp rounds it when it loads the model: a size that isn't one would otherwise be
     * held to less than it takes. A file that can't be stat'ed isn't kept: its
     * next asking reads it again. A header that can't be sized is kept too, and said again
     * ({@link GgufHeaders.Unreadable}); a failure of the reader isn't.
     *
     * @throws GgufHeaders.Unreadable if the file's header can't be sized
     */
    long kvBytes(Found f, int slots, LocalRuntime.Context context) {
        if (slots <= 1 && !context.chosen() || context.size() <= 0) return 0;
        long tokens = (context.size() + 255L) / 256 * 256 * slots;   // llama.cpp's GGML_PAD(n_ctx_seq, 256)
        if (tokens > Integer.MAX_VALUE)
            throw new IllegalArgumentException(f.id() + ": " + slots + " slots of " + context.size() + " tokens is more "
                    + "context than an engine takes");
        Path file = f.file("gguf");
        String gguf = file.toString(), stamp = LocalModels.stamp(file);
        if (stamp.isEmpty()) return kvCacheBytes.applyAsLong(gguf, (int) tokens);
        String key = gguf + "#" + stamp + "#" + tokens;
        String why = unreadable.get(key);
        if (why != null) throw new GgufHeaders.Unreadable(why);
        try { return kvBytes.computeIfAbsent(key, k -> kvCacheBytes.applyAsLong(gguf, (int) tokens)); }
        catch (GgufHeaders.Unreadable e) {
            unreadable.put(key, e.getMessage());
            throw e;
        }
    }
}
