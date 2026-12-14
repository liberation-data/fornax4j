package org.fornax4j.hub;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * What a model file says of itself, without loading it, for showing a model's parts (#899): its precision, and the
 * facts its header gives, each a raw number or a name, and each only where the header says it. Read from the header
 * alone, as a fine-tune's parts are checked ({@link PartHeader}): a GGUF's metadata and tensor table, or a safetensors
 * file's JSON. A file not on disk has only what its name says ({@link #named}).
 *
 * <p>The facts, by key: {@code architecture} (a GGUF's {@code general.architecture}), {@code parameters} (the count of
 * the values in its tensors, as stored: a packed 4-bit safetensors weight counts as its packed shape), {@code layers}
 * and {@code width} (a GGUF's block count and embedding length, or a safetensors text encoder's
 * {@link TextEncoders.Shape}), {@code contextLength} (the context it was trained for), {@code vocabSize} (its
 * tokenizer's tokens), {@code quantization} (a GGUF's file type, {@code Q4_K_M}) and {@code tokenizer} (a GGUF's
 * tokenizer model, {@code gpt2}).
 *
 * @param precision a GGUF's file type as llama.cpp names it ({@code Q4_K_M}, {@code BF16}), or a safetensors file's
 *                  precision word in lower case ({@code int8}, {@code fp8_e4m3fn}, {@code bf16}): from the name
 *                  ({@link Variants}), else, on disk, from the header; null where neither says
 * @param facts     the facts the header gives, in the order above; empty for a file not on disk, or one whose header
 *                  can't be read
 */
public record PartFacts(String precision, Map<String, Object> facts) {
    public PartFacts { facts = facts == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(facts)); }

    /**
     * llama.cpp's file types ({@code llama_ftype}, {@code general.file_type}) by number, as its quantize tool and the
     * files' names spell them; a number not here (a type removed or newer than this list) names none.
     */
    private static final Map<Long, String> FILE_TYPES = Map.ofEntries(
            Map.entry(0L, "F32"), Map.entry(1L, "F16"), Map.entry(2L, "Q4_0"), Map.entry(3L, "Q4_1"),
            Map.entry(7L, "Q8_0"), Map.entry(8L, "Q5_0"), Map.entry(9L, "Q5_1"), Map.entry(10L, "Q2_K"),
            Map.entry(11L, "Q3_K_S"), Map.entry(12L, "Q3_K_M"), Map.entry(13L, "Q3_K_L"), Map.entry(14L, "Q4_K_S"),
            Map.entry(15L, "Q4_K_M"), Map.entry(16L, "Q5_K_S"), Map.entry(17L, "Q5_K_M"), Map.entry(18L, "Q6_K"),
            Map.entry(19L, "IQ2_XXS"), Map.entry(20L, "IQ2_XS"), Map.entry(21L, "Q2_K_S"), Map.entry(22L, "IQ3_XS"),
            Map.entry(23L, "IQ3_XXS"), Map.entry(24L, "IQ1_S"), Map.entry(25L, "IQ4_NL"), Map.entry(26L, "IQ3_S"),
            Map.entry(27L, "IQ3_M"), Map.entry(28L, "IQ2_S"), Map.entry(29L, "IQ2_M"), Map.entry(30L, "IQ4_XS"),
            Map.entry(31L, "IQ1_M"), Map.entry(32L, "BF16"), Map.entry(36L, "TQ1_0"), Map.entry(37L, "TQ2_0"),
            Map.entry(38L, "MXFP4"), Map.entry(39L, "NVFP4"), Map.entry(40L, "Q1_0"), Map.entry(41L, "Q2_0"),
            Map.entry(42L, "F8_E4M3"));

    /** llama.cpp's flag on a file type it guessed from the tensors, not one the file was quantized to. */
    private static final long GUESSED = 1024;

    /** A safetensors tensor's dtype as a precision word, as {@link Variants} reads one in a name. */
    private static final Map<String, String> DTYPES = Map.of("BF16", "bf16", "F16", "fp16", "F32", "fp32",
            "F64", "fp64", "F8_E4M3", "fp8_e4m3fn", "F8_E5M2", "fp8_e5m2", "I8", "int8");

    /** The file type {@code general.file_type} names, as llama.cpp spells it ({@code Q4_K_M}); empty for one it doesn't know. */
    public static Optional<String> fileType(Object generalFileType) {
        if (!(generalFileType instanceof Number n) || n.longValue() < 0) return Optional.empty();
        return Optional.ofNullable(FILE_TYPES.get(n.longValue() & ~GUESSED));
    }

    /** What a file's name alone says: its precision ({@link Variants}), a GGUF's in upper case as its type is spelled. */
    public static PartFacts named(String path) {
        return new PartFacts(Variants.of(path).map(v -> PartHeader.isGguf(path) ? v.toUpperCase(Locale.ROOT) : v).orElse(null),
                Map.of());
    }

    /**
     * The facts of a file on disk, from its header; what its name says ({@link #named}) for one that is neither a GGUF
     * nor a safetensors file (an ONNX model, a whisper.cpp {@code .bin}), or whose header can't be read: one over
     * {@link RepoIndex#maxRead} among them, as a header read from the Hub is capped, since a file in the cache is
     * anyone's and its metadata's strings are kept as they are read.
     */
    public static PartFacts of(Path file) {
        String name = file.getFileName().toString();
        PartFacts byName = named(name);
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".gguf") && !lower.endsWith(".safetensors")) return byName;
        try (InputStream in = new RepoIndex.Capped(Files.newInputStream(file), RepoIndex.maxRead(PartHeader.isGguf(name)))) {
            if (PartHeader.isGguf(name)) return GgufHeader.table(in).map(t -> gguf(t, byName)).orElse(byName);
            return PartHeader.safetensors(in).map(j -> safetensors(j, byName)).orElse(byName);
        } catch (IOException | RuntimeException e) {
            return byName;
        }
    }

    /** A GGUF's facts, from its metadata and tensor table. */
    private static PartFacts gguf(GgufHeader.Table t, PartFacts byName) {
        Map<String, Object> h = t.metadata(), facts = new LinkedHashMap<>();
        String arch = h.get("general.architecture") instanceof String a ? a : null;
        if (arch != null) facts.put("architecture", arch);
        Long parameters = parameters(PartHeader.of(t));
        if (parameters != null) facts.put("parameters", parameters);
        if (arch != null) {
            put(facts, "layers", h.get(arch + ".block_count"));
            put(facts, "width", h.get(arch + ".embedding_length"));
            put(facts, "contextLength", h.get(arch + ".context_length"));
        }
        Long tokens = t.arrayLengths().get("tokenizer.ggml.tokens");
        if (tokens != null && tokens > 0) facts.put("vocabSize", tokens);
        else if (arch != null) put(facts, "vocabSize", h.get(arch + ".vocab_size"));
        Optional<String> type = fileType(h.get("general.file_type"));
        type.ifPresent(q -> facts.put("quantization", q));
        if (h.get("tokenizer.ggml.model") instanceof String tok && !tok.isBlank()) facts.put("tokenizer", tok);
        return new PartFacts(type.orElse(byName.precision()), facts);
    }

    /** A safetensors file's facts, from its JSON header. */
    private static PartFacts safetensors(Map<String, Object> json, PartFacts byName) {
        Map<String, Object> facts = new LinkedHashMap<>();
        Long parameters = parameters(PartHeader.of(json));
        if (parameters != null) facts.put("parameters", parameters);
        TextEncoders.safetensorsShape(json).ifPresent(s -> {
            facts.put("layers", (long) s.layers());
            facts.put("width", (long) s.width());
        });
        return new PartFacts(byName.precision() != null ? byName.precision() : dtype(json), facts);
    }

    /** The values in a header's tensors; null for none, or too many to count. */
    private static Long parameters(PartHeader header) {
        try {
            long n = 0;
            for (PartHeader.Tensor t : header.tensors.values()) {
                if (java.util.Arrays.stream(t.shape()).anyMatch(d -> d < 0)) return null;   // a dimension that isn't a count
                n = Math.addExact(n, t.elements());
            }
            return n > 0 ? n : null;
        } catch (ArithmeticException tooMany) {
            return null;
        }
    }

    /** The precision most of a safetensors file's values are in, by its tensors' dtypes; null where none is a precision. */
    private static String dtype(Map<String, Object> json) {
        Map<String, Long> by = new LinkedHashMap<>();
        for (var e : json.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> t) || !(t.get("dtype") instanceof String d) || !DTYPES.containsKey(d)) continue;
            if (!(t.get("shape") instanceof List<?> dims)) continue;
            long n = 1;
            try {
                for (Object o : dims) if (o instanceof Long l && l > 0) n = Math.multiplyExact(n, l);
                by.merge(d, n, Math::addExact);
            } catch (ArithmeticException tooMany) {
                return null;   // a shape no file has: no precision to tell from it
            }
        }
        return by.entrySet().stream().max(Map.Entry.comparingByValue()).map(e -> DTYPES.get(e.getKey())).orElse(null);
    }

    /** A whole count from 1 up, as a fact; nothing for anything else. */
    private static void put(Map<String, Object> facts, String key, Object v) {
        if ((v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) && ((Number) v).longValue() > 0)
            facts.put(key, ((Number) v).longValue());
    }
}
