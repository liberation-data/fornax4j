package org.fornax4j.hub;

import org.fornax4j.api.internal.Titles;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/**
 * What a GGUF's header says of a model, without loading it: the width of its embeddings, the longest context it was
 * trained for, and its own name ({@code general.name}, "BGE M3"), trimmed, where it is one to show ({@link #name}). Each is null where the header doesn't say,
 * rather than guessed, and all are where the header is damaged or cut short ({@link GgufHeader#contents} refuses it):
 * what it lost could change what the rest means.
 */
public record ModelFacts(Integer dimensions, Integer contextLength, String name) {
    /** Nothing known: a file that isn't here, isn't a GGUF, or whose header is damaged. */
    public static final ModelFacts NONE = new ModelFacts(null, null, null);

    /** A model whose file doesn't name it. */
    public ModelFacts(Integer dimensions, Integer contextLength) {
        this(dimensions, contextLength, null);
    }

    /** The facts of the model in {@code gguf}, which llama.cpp loads; its dimensions only if it is loaded to embed. */
    public static ModelFacts of(Path gguf, boolean embeds) { return of(gguf, embeds, "llama.cpp"); }

    /**
     * The facts of the model in {@code gguf}, which {@code engine} loads: its tensors' names are held to that engine's
     * limit ({@link GgufHeader#nameLimit}), so a stable-diffusion.cpp model's longer names don't hide what it says.
     */
    public static ModelFacts of(Path gguf, boolean embeds, String engine) {
        Map<String, Object> h;
        try {
            h = GgufHeader.contents(gguf, engine).metadata();
        } catch (IOException e) {
            return NONE;   // missing, not a GGUF, or a header not read to its end
        }
        if (!(h.get("general.architecture") instanceof String arch)) return NONE;
        return new ModelFacts(embeds ? dimensions(h, arch) : null, positive(h.get(arch + ".context_length")),
                name(h.get("general.name")));
    }

    /**
     * {@code general.name}, trimmed, if it is one to show people ({@link Titles#fit}); else none, so the model is shown
     * by its id: the file is anyone's, and its name goes as it is to every client that lists models.
     */
    private static String name(Object v) { return v instanceof String s ? Titles.fit(s) : null; }

    /**
     * The width a model embeds to: {@code embedding_length_out} where the header gives one (EmbeddingGemma's 768 over
     * a hidden size of 512), else the hidden size. A model with dense layers after its pooling may embed to another
     * width than either, so then none.
     */
    private static Integer dimensions(Map<String, Object> h, String arch) {
        if (h.keySet().stream().anyMatch(k -> k.startsWith(arch + ".dense_"))) return null;
        Integer out = positive(h.get(arch + ".embedding_length_out"));
        if (out != null) return out;
        return positive(h.get(arch + ".embedding_length"));
    }

    /** A width or a context: a whole number from 1 to the largest int (GGUF stores them as uint32), else none. */
    private static Integer positive(Object v) {
        return (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte)
                && ((Number) v).longValue() > 0 && ((Number) v).longValue() <= Integer.MAX_VALUE ? ((Number) v).intValue() : null;
    }
}
