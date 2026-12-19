package org.fornax4j.llama;

import org.fornax4j.LocalModels;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelSet.Kind;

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
    /** A KV cache's bytes: GGUF, context tokens, the sequences that share them, whether the window cache is full. */
    @FunctionalInterface
    interface KvBytes {
        long bytes(String gguf, int contextTokens, int sequences, boolean fullWindowCache);
    }

    private final int parallel;
    private final boolean fullWindowCache;
    private final KvBytes kvCacheBytes;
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
     * @param parallel        the slots a chat model is loaded with ({@code parallel}, 1 for none)
     * @param fullWindowCache whether a sliding-window model's window cache is as large as its context
     *                        ({@link org.fornax4j.LocalRuntime.Settings#fullWindowCache})
     * @param kvCacheBytes    the KV cache's size: {@code LlamaProvider::kvCacheBytes}, but in tests;
     *                        {@link GgufHeaders.Unreadable} for a file whose header can't be sized
     */
    ChatSlots(int parallel, boolean fullWindowCache, KvBytes kvCacheBytes) {
        this.parallel = parallel;
        this.fullWindowCache = fullWindowCache;
        this.kvCacheBytes = kvCacheBytes;
    }

    /** With a full window cache, and the KV cache's size (GGUF, context tokens) the same for any number of slots. */
    ChatSlots(int parallel, ToLongBiFunction<String, Integer> kvCacheBytes) {
        this(parallel, true, (gguf, tokens, sequences, full) -> kvCacheBytes.applyAsLong(gguf, tokens));
    }

    /** Whether a sliding-window model is loaded with its window cache as large as its context. */
    boolean fullWindowCache() { return fullWindowCache; }

    /**
     * A model's slots: {@code parallel} for a chat model, except a vision model, whose images a model with slots can't
     * take; 1 for the rest (embeddings run one call at a time).
     */
    int slots(Found f) {
        return f.use() == Capability.CHAT && !(f.set() != null && f.set().kind() == Kind.VISION) ? parallel : 1;
    }

    /**
     * The KV cache a model loaded with {@code slots} slots holds besides its weights, each with {@code context}'s
     * tokens, worked out from its GGUF's header once a file and size. Counted for every size, one slot and the default
     * included: what a model takes depends on its size alone, so a model loaded with the default and one loaded with
     * the same size asked for are held to the same figure, and a listing says what a load takes. 0 for a context of no
     * known size (the model's own, its header not saying). Each slot's context is counted rounded up to a multiple of
     * 256 tokens, as llama.cpp rounds it when it loads the model: a size that isn't one would otherwise be held to less
     * than it takes. A sliding-window model's window layers count each slot's window, not its context, without a full
     * window cache ({@link #fullWindowCache}). A file that can't be stat'ed isn't kept: its next asking reads it again. A header that can't be
     * sized is kept too, and said again ({@link GgufHeaders.Unreadable}); a failure of the reader isn't.
     *
     * @throws GgufHeaders.Unreadable if the file's header can't be sized
     */
    long kvBytes(Found f, int slots, LocalRuntime.Context context) {
        if (context.size() <= 0) return 0;
        long tokens = (context.size() + 255L) / 256 * 256 * slots;   // llama.cpp's GGML_PAD(n_ctx_seq, 256)
        if (tokens > Integer.MAX_VALUE)
            throw new IllegalArgumentException(f.id() + ": " + slots + " slots of " + context.size() + " tokens is more "
                    + "context than an engine takes");
        Path file = f.file("gguf");
        String gguf = file.toString(), stamp = LocalModels.stamp(file);
        if (stamp.isEmpty()) return kvCacheBytes.bytes(gguf, (int) tokens, slots, fullWindowCache);
        String key = gguf + "#" + stamp + "#" + tokens + "#" + slots;
        String why = unreadable.get(key);
        if (why != null) throw new GgufHeaders.Unreadable(why);
        try { return kvBytes.computeIfAbsent(key, k -> kvCacheBytes.bytes(gguf, (int) tokens, slots, fullWindowCache)); }
        catch (GgufHeaders.Unreadable e) {
            unreadable.put(key, e.getMessage());
            throw e;
        }
    }
}
