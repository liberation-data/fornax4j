package org.liberationdata.fornax.hub;

import org.liberationdata.fornax.Json;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether a text encoder can stand in for an image set's own (#758): a replacement, such as a fine-tune of the same
 * language model published as a GGUF for stable-diffusion.cpp's {@code --llm}, is read and checked before anything
 * loads, as stable-diffusion.cpp would load a model of another shape and fail inside its graph, or draw noise. Each
 * file's shape comes from its header alone: a GGUF's {@code general.architecture}, {@code <arch>.embedding_length} and
 * {@code <arch>.block_count}; a safetensors file's embedding table ({@code ...embed_tokens.weight}, its second
 * dimension) and its count of {@code layers.N} blocks, as it names no architecture.
 */
public final class TextEncoders {
    private TextEncoders() {}

    /**
     * A text encoder's shape: its architecture (null for a safetensors file, which doesn't name one), the width it
     * embeds tokens to, and its number of transformer blocks.
     */
    public record Shape(String architecture, int width, int layers) {
        /** "qwen3vl, 2560 wide, 36 layers", or without the architecture where the file names none. */
        public String words() {
            return (architecture == null ? "" : architecture + ", ") + width + " wide, " + layers + " layers";
        }
    }

    /** The most of a safetensors header this reads: 64 MiB, many times a large model's (a 7B's is under 100 KB). */
    static final long MAX_SAFETENSORS_HEADER = 64L << 20;

    /**
     * A language model block's key after the embedding's prefix: {@code layers.N.} straight after it, so a tower nested
     * under the same prefix ({@code model.vision_tower.encoder.layers.N}) isn't counted as the language model's.
     */
    private static final Pattern LAYER = Pattern.compile("^layers\\.(\\d+)\\.");

    /** The shape of a GGUF or safetensors text encoder, from its header; empty for a file that is neither, or damaged. */
    public static Optional<Shape> shape(Path file) {
        Map<String, Object> h = GgufHeader.read(file);
        if (h.get("general.architecture") instanceof String arch) {
            int width = positive(h.get(arch + ".embedding_length")), layers = positive(h.get(arch + ".block_count"));
            return width > 0 && layers > 0 ? Optional.of(new Shape(arch, width, layers)) : Optional.empty();
        }
        return safetensors(file);
    }

    /**
     * Why {@code replacement} can't stand in for {@code own}, an image set's text encoder, in words naming both shapes;
     * empty when it can: the same width and number of layers, and the same architecture where both files name one. A
     * replacement whose header can't be read is refused; an own encoder whose header can't be read checks nothing, as
     * there is nothing to hold the replacement to.
     */
    public static Optional<String> mismatch(Path own, Path replacement) {
        Optional<Shape> theirs = shape(replacement);
        if (theirs.isEmpty())
            return Optional.of(replacement.getFileName() + " isn't a text encoder Fornax4j can read: it needs a GGUF or "
                    + "safetensors language model");
        Optional<Shape> ours = shape(own);
        if (ours.isEmpty()) return Optional.empty();
        Shape o = ours.get(), t = theirs.get();
        boolean archDiffers = o.architecture() != null && t.architecture() != null && !o.architecture().equals(t.architecture());
        if (!archDiffers && o.width() == t.width() && o.layers() == t.layers()) return Optional.empty();
        return Optional.of(replacement.getFileName() + " doesn't fit in place of " + own.getFileName() + ": it is "
                + t.words() + ", and the image model was trained with " + o.words());
    }

    private static Optional<Shape> safetensors(Path file) {
        Map<String, Object> header;
        try (InputStream in = Files.newInputStream(file)) {
            byte[] len = in.readNBytes(8);
            if (len.length < 8) return Optional.empty();
            long n = ByteBuffer.wrap(len).order(ByteOrder.LITTLE_ENDIAN).getLong();
            if (n < 2 || n > MAX_SAFETENSORS_HEADER) return Optional.empty();
            byte[] json = in.readNBytes((int) n);
            if (json.length < n || json[0] != '{') return Optional.empty();
            if (!(Json.parse(new String(json, StandardCharsets.UTF_8)) instanceof Map<?, ?> m)) return Optional.empty();
            @SuppressWarnings("unchecked") Map<String, Object> typed = (Map<String, Object>) m;
            header = typed;
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
        int width = 0;
        String prefix = null;
        for (var e : header.entrySet()) {
            if (!e.getKey().endsWith("embed_tokens.weight") || !(e.getValue() instanceof Map<?, ?> t)) continue;
            if (t.get("shape") instanceof List<?> shape && shape.size() == 2) {
                width = positive(shape.get(1));
                prefix = e.getKey().substring(0, e.getKey().length() - "embed_tokens.weight".length());
                break;
            }
        }
        if (width <= 0) return Optional.empty();
        Set<String> blocks = new HashSet<>();
        for (String key : header.keySet()) {
            if (!key.startsWith(prefix)) continue;   // the language model's own blocks, not a vision tower's
            Matcher m = LAYER.matcher(key.substring(prefix.length()));
            if (m.find()) blocks.add(m.group(1));
        }
        return blocks.isEmpty() ? Optional.empty() : Optional.of(new Shape(null, width, blocks.size()));
    }

    private static int positive(Object v) {
        if (!(v instanceof Number n)) return 0;
        long l = n.longValue();
        return l > 0 && l <= Integer.MAX_VALUE ? (int) l : 0;
    }
}
