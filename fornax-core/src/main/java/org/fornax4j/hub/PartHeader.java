package org.fornax4j.hub;

import org.fornax4j.Json;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * A model file's header as a fine-tune's part is held to its base's ({@link FineTunes}): which tensors it has, and each
 * one's logical shape, whatever its dtype or quantization, read from a GGUF's tensor table or a safetensors header
 * without the weights. The engine loads the fine-tune's file where the base's goes, into the graph built for the base's
 * shapes; a file of another shape would fail there, or draw noise, so it is refused before anything is downloaded.
 *
 * <p>Two files of one model compare equal across formats and precisions: names lose the {@code model.diffusion_model.}
 * prefix (ComfyUI-GGUF drops it, ComfyUI's checkpoints keep it); a GGUF's dimensions, which ggml orders fastest-varying
 * first, are reversed to safetensors' order; ComfyUI's quantization leaves out its auxiliary tensors (a module's
 * {@code .comfy_quant} config, its scales and codebook, the {@code U8} tensors stable-diffusion.cpp reads only as
 * configuration); and a packed 4-bit weight, two values to a byte, is its unpacked shape (stable-diffusion.cpp's
 * {@code safetensors_io.cpp} reads all of these so). A text encoder is held to its base's by {@link TextEncoders.Shape}
 * instead (#758): a GGUF of a language model names its tensors as llama.cpp does, not as the safetensors file it stands
 * in for; one that names them as the safetensors file does, without llama.cpp's metadata, has its shape from its tensors
 * ({@link TextEncoders#namedShape}, #968). An {@code I8} weight without a {@code .comfy_quant} config is refused, as
 * stable-diffusion.cpp reads one as int8 only with its config, and would read it without its scales.
 */
final class PartHeader {
    /** The prefix ComfyUI's checkpoints give a diffusion model's tensors, which ComfyUI-GGUF's files don't. */
    private static final String DIFFUSION_PREFIX = "model.diffusion_model.";

    /**
     * The suffixes of ComfyUI's quantization's auxiliary tensors (stable-diffusion.cpp's safetensors reader): a module's
     * config, an fp8 activation scale, an int8 or fp8 weight's scales, a packed 4-bit weight's channel scales and codebook.
     */
    private static final List<String> AUXILIARY = List.of(".comfy_quant", ".scale_input", ".input_scale", ".scale_weight",
            ".weight_scale", ".weight_s_channel", ".weight_s_rel", ".weight_codebook");

    /** ComfyUI's marker of a scaled-fp8 checkpoint, a tensor of its own. */
    private static final Set<String> MARKERS = Set.of("scaled_fp8");

    /**
     * A tensor's logical shape, in safetensors' order (the slowest-varying first), and whether ComfyUI quantized its
     * module, so that a packed 4-bit weight's last dimension may be half its logical one.
     */
    record Tensor(long[] shape, boolean quantized) {
        long elements() { return Arrays.stream(shape).reduce(1, Math::multiplyExact); }

        String words() { return Arrays.toString(shape); }
    }

    /** Whether the header is a GGUF's (else a safetensors file's). */
    final boolean gguf;
    /** Its tensors by name, without the diffusion prefix, sorted, so a mismatch is named the same each time. */
    final Map<String, Tensor> tensors;
    /** Its shape as a text encoder, where it is one Fornax4j can read. */
    final Optional<TextEncoders.Shape> encoder;
    /** A GGUF's longest tensor name, in bytes, as its table says ({@link GgufHeader.Table#longestName}); 0 for safetensors. */
    final int longestName;
    /** The first {@code I8} weight with no {@code .comfy_quant} config, by name, which the engine can't read as int8; else empty. */
    final Optional<String> unconfiguredInt8;

    private PartHeader(boolean gguf, Map<String, Tensor> tensors, Optional<TextEncoders.Shape> encoder, int longestName,
            Optional<String> unconfiguredInt8) {
        this.gguf = gguf;
        this.tensors = tensors;
        this.encoder = encoder;
        this.longestName = longestName;
        this.unconfiguredInt8 = unconfiguredInt8;
    }

    /**
     * A GGUF's header, from its tensor table and metadata. Its shape as a text encoder is its metadata's, else its
     * tensors' where it names them as a safetensors file does.
     */
    static PartHeader of(GgufHeader.Table table) {
        Map<String, Tensor> tensors = new TreeMap<>();
        Map<String, long[]> named = new java.util.LinkedHashMap<>();   // the table's order, as a safetensors header's
        table.shapes().forEach((name, ne) -> {
            long[] shape = ne.clone();
            for (int i = 0, j = shape.length - 1; i < j; i++, j--) { long t = shape[i]; shape[i] = shape[j]; shape[j] = t; }
            tensors.put(name(name), new Tensor(shape, false));
            named.put(name, shape);
        });
        Optional<TextEncoders.Shape> encoder = TextEncoders.shape(table.metadata()).or(() -> TextEncoders.namedShape(named));
        return new PartHeader(true, tensors, encoder, table.longestName(), Optional.empty());
    }

    /** A safetensors file's header, from its JSON ({@link #safetensors}). */
    static PartHeader of(Map<String, Object> json) {
        Map<String, Tensor> tensors = new TreeMap<>();
        Set<String> quantized = new java.util.HashSet<>(), configured = new java.util.HashSet<>();
        for (String key : json.keySet()) {
            if (key.endsWith(".comfy_quant") || key.endsWith(".weight_codebook"))
                quantized.add(key.substring(0, key.lastIndexOf('.')));
            if (key.endsWith(".comfy_quant")) configured.add(key.substring(0, key.lastIndexOf('.')));
        }
        String unconfiguredInt8 = null;
        for (var e : json.entrySet()) {
            String key = e.getKey();
            if (key.equals("__metadata__") || MARKERS.contains(key) || AUXILIARY.stream().anyMatch(key::endsWith)) continue;
            if (!(e.getValue() instanceof Map<?, ?> t) || "U8".equals(t.get("dtype"))) continue;   // U8: configuration, not weights
            if (!(t.get("shape") instanceof List<?> dims)) continue;
            long[] shape = new long[dims.size()];
            // a dimension that isn't a whole count (negative, fractional, too big for a long, not a number) is -1, which
            // fits no base's: the element count of a shape with two of them could otherwise equal the base's
            for (int i = 0; i < shape.length; i++) shape[i] = dims.get(i) instanceof Long n && n >= 0 ? n : -1;
            String module = key.endsWith(".weight") ? key.substring(0, key.length() - ".weight".length()) : null;
            tensors.put(name(key), new Tensor(shape, module != null && quantized.contains(module)));
            if (module != null && "I8".equals(t.get("dtype")) && !configured.contains(module)
                    && (unconfiguredInt8 == null || key.compareTo(unconfiguredInt8) < 0))
                unconfiguredInt8 = key;   // the first by name, so a refusal names the same one each time
        }
        return new PartHeader(false, tensors, TextEncoders.safetensorsShape(json), 0, Optional.ofNullable(unconfiguredInt8));
    }

    private static String name(String tensor) {
        return tensor.startsWith(DIFFUSION_PREFIX) ? tensor.substring(DIFFUSION_PREFIX.length()) : tensor;
    }

    /** Whether a path names a GGUF, by its extension, else a safetensors file. */
    static boolean isGguf(String path) { return GgufFiles.isGguf(path); }

    /** Whether a path in a repo names a file a part can be: a GGUF or a safetensors file. */
    static boolean isWeights(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        return p.endsWith(".gguf") || p.endsWith(".safetensors");
    }

    /**
     * The header of a file on disk; empty for one that is neither format, or damaged, or whose header is over
     * {@link RepoIndex#MAX_TABLE_BYTES}: read through the same cap ({@link RepoIndex#maxRead}) as a header from the Hub,
     * as a file in the cache is whatever its repo put there. A GGUF's table has no length of its own to refuse, unlike a
     * safetensors header's, so the cap is what stops a hostile one's metadata and tensors from being kept whole.
     */
    static Optional<PartHeader> read(Path file) {
        boolean gguf = isGguf(file.getFileName().toString());
        try (InputStream in = new RepoIndex.Capped(Files.newInputStream(file), RepoIndex.maxRead(gguf))) {
            return gguf ? GgufHeader.table(in).map(PartHeader::of) : safetensors(in).map(PartHeader::of);
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** The header of {@code path} in {@code repo} at {@code commit}, by a {@code Range} request; empty as {@link #read(Path)} is. */
    static Optional<PartHeader> read(RepoIndex index, String repo, String commit, String path) throws IOException {
        return isGguf(path) ? index.ggufHeader(repo, commit, path).map(PartHeader::of)
                : index.safetensorsHeader(repo, commit, path).map(PartHeader::of);
    }

    /**
     * A safetensors header from the start of {@code in}: its 8-byte little-endian length, then that much JSON, at most
     * {@link TextEncoders#MAX_SAFETENSORS_HEADER}. Empty for bytes that aren't one (too short, too long, not a JSON
     * object).
     *
     * @throws IOException when the stream fails while it is read
     */
    static Optional<Map<String, Object>> safetensors(InputStream in) throws IOException {
        byte[] len = in.readNBytes(8);
        if (len.length < 8) return Optional.empty();
        long n = ByteBuffer.wrap(len).order(ByteOrder.LITTLE_ENDIAN).getLong();
        if (n < 2 || n > TextEncoders.MAX_SAFETENSORS_HEADER) return Optional.empty();
        byte[] json = in.readNBytes((int) n);
        if (json.length < n || json[0] != '{') return Optional.empty();
        try {
            if (!(Json.parse(new String(json, StandardCharsets.UTF_8)) instanceof Map<?, ?> m)) return Optional.empty();
            @SuppressWarnings("unchecked") Map<String, Object> typed = (Map<String, Object>) m;
            return Optional.of(typed);
        } catch (RuntimeException e) {   // not JSON
            return Optional.empty();
        }
    }

    /**
     * Why this file can't stand in for {@code base}, its base's in the same role, in words naming the first tensor that
     * differs (by name), or both shapes for a text encoder; empty when it can. {@code textEncoder}: the role is a text
     * encoder's, held to its base's by its {@link TextEncoders.Shape} where both can be read.
     */
    Optional<String> mismatch(PartHeader base, boolean textEncoder) {
        if (unconfiguredInt8.isPresent())
            return Optional.of("its int8 weight " + unconfiguredInt8.get() + " has no .comfy_quant config, without which "
                    + "stable-diffusion.cpp reads int8 weights without their scales");
        if (textEncoder && encoder.isPresent() && base.encoder.isPresent()) {
            if (TextEncoders.fits(base.encoder.get(), encoder.get())) return Optional.empty();
            return Optional.of("it is a text encoder of " + encoder.get().words() + ", and the base's is of "
                    + base.encoder.get().words());
        }
        if (textEncoder && encoder.isEmpty() && base.encoder.isPresent())
            return Optional.of("it isn't a text encoder Fornax4j can read, and the base's is of " + base.encoder.get().words());
        if (textEncoder && gguf != base.gguf)   // llama.cpp's names and the safetensors file's aren't the same tensors' names
            return Optional.of("the base's text encoder's shape can't be read from its header, to hold this one to it");
        for (var e : base.tensors.entrySet()) {
            Tensor theirs = tensors.get(e.getKey());
            if (theirs == null) return Optional.of("it has no " + e.getKey() + ", which the base has");
            if (!same(e.getValue(), theirs, gguf != base.gguf)) return Optional.of(e.getKey() + " is " + theirs.words() + " in it, and "
                    + e.getValue().words() + " in the base");
        }
        for (String name : tensors.keySet())
            if (!base.tensors.containsKey(name)) return Optional.of("it has " + name + ", which the base hasn't");
        return Optional.empty();
    }

    /**
     * Whether two tensors have one logical shape: the same dimensions; a packed 4-bit weight's last one half the other's;
     * or, of a GGUF and a safetensors file, the same count of values in another number of dimensions, as ggml holds four
     * at most and ComfyUI-GGUF folds a video VAE's five-dimensional convolutions into fewer.
     */
    private static boolean same(Tensor base, Tensor theirs, boolean formatsDiffer) {
        if (Arrays.stream(theirs.shape()).anyMatch(d -> d < 0)) return false;   // a dimension the header didn't give as a count
        if (Arrays.equals(base.shape(), theirs.shape())) return true;
        int n = base.shape().length;
        if (n > 0 && n == theirs.shape().length && (base.quantized() || theirs.quantized())
                && Arrays.equals(Arrays.copyOf(base.shape(), n - 1), Arrays.copyOf(theirs.shape(), n - 1))) {
            long b = base.shape()[n - 1], t = theirs.shape()[n - 1];
            if (theirs.quantized() && t * 2 == b || base.quantized() && b * 2 == t) return true;
        }
        try {
            return formatsDiffer && n != theirs.shape().length && base.elements() == theirs.elements();
        } catch (ArithmeticException tooMany) {
            return false;
        }
    }
}
