package org.fornax4j.hub;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
        if (h.get("general.architecture") instanceof String) return shape(h);
        return safetensors(file);
    }

    /**
     * The shape a GGUF's header ({@link GgufHeader#read}, or the start of one: the keys are before its tokenizer) gives
     * its text encoder; empty for a header without the architecture, width or layers.
     */
    public static Optional<Shape> shape(Map<String, Object> header) {
        if (!(header.get("general.architecture") instanceof String arch)) return Optional.empty();
        int width = positive(header.get(arch + ".embedding_length")), layers = positive(header.get(arch + ".block_count"));
        return width > 0 && layers > 0 ? Optional.of(new Shape(arch, width, layers)) : Optional.empty();
    }

    /**
     * Whether a text encoder of shape {@code theirs} can stand in for one of shape {@code own}: the same width and
     * number of layers, and the same architecture where both name one (a safetensors file names none, so its width and
     * layers are all there is to hold another to). The one rule {@link #mismatch} and {@link #imageSets} share.
     */
    public static boolean fits(Shape own, Shape theirs) {
        boolean archDiffers = own.architecture() != null && theirs.architecture() != null
                && !own.architecture().equals(theirs.architecture());
        return !archDiffers && own.width() == theirs.width() && own.layers() == theirs.layers();
    }

    /**
     * The catalogue's image sets a file is a text encoder for, when its model card ({@link ModelCard#of}, pulled beside
     * it) says it is one ({@link ModelCard#textEncoder}): each set whose own encoder's shape, as the catalogue records it
     * ({@link ModelCatalog#textEncoderShape}), {@link #fits} the file's, those whose architecture is the file's own
     * first, then in the catalogue's order. Empty when the card doesn't say so, or there is no card: the file is then
     * what its header says. An empty list when it says so but no set here fits, or the file's shape can't be read:
     * which image model it is for is never guessed. Its header is read from the file.
     */
    public static Optional<List<ModelSet>> imageSets(Path file) { return imageSets(file, null); }

    /** {@link #imageSets(Path)}, with the file's GGUF header already read ({@code header}; null to read it). */
    public static Optional<List<ModelSet>> imageSets(Path file, Map<String, Object> header) {
        if (!ModelCard.of(file).map(ModelCard::textEncoder).orElse(false)) return Optional.empty();
        Optional<Shape> theirs = header != null && header.get("general.architecture") instanceof String ? shape(header) : shape(file);
        return Optional.of(theirs.map(TextEncoders::imageSets).orElse(List.of()));
    }

    /** The image sets a text encoder of this shape {@link #fits}, by {@link #imageSets(Path)}'s order. */
    public static List<ModelSet> imageSets(Shape theirs) {
        List<ModelSet> exact = new ArrayList<>(), fit = new ArrayList<>();
        for (ModelSet m : ModelCatalog.of(ModelSet.Kind.IMAGE)) {
            Optional<Shape> own = ModelCatalog.textEncoderShape(m);
            if (own.isEmpty() || !fits(own.get(), theirs)) continue;
            (theirs.architecture() != null && theirs.architecture().equals(own.get().architecture()) ? exact : fit).add(m);
        }
        exact.addAll(fit);
        return List.copyOf(exact);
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
        if (fits(o, t)) return Optional.empty();
        return Optional.of(replacement.getFileName() + " doesn't fit in place of " + own.getFileName() + ": it is "
                + t.words() + ", and the image model was trained with " + o.words());
    }

    /**
     * {@link #mismatch} as a refusal says it to whoever asked for the replacement for the image set {@code setId}: the
     * same words from {@code fornax image --text-encoder}, a server's {@code text_encoder} and fornax-api's
     * {@code ImageRequest.withTextEncoder}.
     */
    public static Optional<String> refusal(String setId, Path own, Path replacement) {
        return mismatch(own, replacement).map(why -> why + ". " + setId + " needs a text encoder of the model it was "
                + "trained with, or a fine-tune of it.");
    }

    /**
     * The text encoder a request names, if it is on disk already: a path to a file that exists; an
     * {@code org/name[@commit][:TAG]} reference whose file the cache has ({@link FornaxHub#cached}); or a catalogue
     * language model's alias ({@code qwen3-vl-4b}) whose files are all downloaded, its GGUF. From the disk alone: the Hub
     * is never asked, and nothing is downloaded, as a request (a server's {@code text_encoder}, fornax-api's
     * {@code ImageRequest.withTextEncoder}) is for an image model, whose downloads its caller allowed, not for another
     * file it names. Empty for a name that is none of these, or isn't on disk; whether the file is a text encoder at all
     * is {@link #mismatch}'s to say.
     *
     * @throws IllegalArgumentException for the alias of a catalogue model that is no language model (an image set, a
     *                                  speech model): it has no text encoder to give
     */
    public static Optional<Path> onDisk(String name, FornaxHub hub) {
        return ModelReferences.isPath(name) ? Optional.of(Path.of(name)) : cached(name, hub);
    }

    /**
     * {@link #onDisk} for a name that is never taken for a path: a catalogue language model's alias or an
     * {@code org/name[@commit][:TAG]} reference, looked up in the cache and model folders alone, as a server takes a
     * client's {@code text_encoder}, so that no answer to a request says whether a file is on its machine. Empty for
     * anything else, a path among them, without looking at the disk for it.
     *
     * @throws IllegalArgumentException as {@link #onDisk} throws it
     */
    public static Optional<Path> cached(String name, FornaxHub hub) {
        var alias = ModelCatalog.byName(name);
        if (alias.isPresent()) {
            ModelSet m = alias.get();
            if (m.kind() != ModelSet.Kind.CHAT && m.kind() != ModelSet.Kind.VISION)
                throw new IllegalArgumentException(m.id() + " is " + m.kind().aNoun() + ", not a text encoder: name a "
                        + "language model's GGUF by path, org/name:TAG or a chat model's alias");
            var status = hub.status(m);
            return status.available() ? Optional.ofNullable(status.paths().get("gguf")) : Optional.empty();
        }
        return ModelRef.tryParse(name).flatMap(hub::cached);
    }

    /**
     * Whether {@link #cached} takes {@code name} at all: a catalogue model's alias or an {@code org/name[@commit][:TAG]}
     * reference, read from the name alone. Anything else (a path among them) is what a server's {@code text_encoder} and
     * Fornax4j Studio's {@code textEncoder} refuse as a bad request before any lookup, whether or not a file is there,
     * as a client names a model in the cache, never a file on the machine that runs it.
     */
    public static boolean namesCachedModel(String name) {
        return ModelCatalog.byName(name).isPresent() || ModelRef.tryParse(name).isPresent();
    }

    private static Optional<Shape> safetensors(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            return PartHeader.safetensors(in).flatMap(TextEncoders::safetensorsShape);
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * The shape a safetensors header (its JSON, {@link PartHeader#safetensors}) gives its text encoder, by
     * {@link #namedShape}; empty for a header without the embedding table or the blocks.
     */
    static Optional<Shape> safetensorsShape(Map<String, Object> header) {
        Map<String, long[]> tensors = new LinkedHashMap<>();
        for (var e : header.entrySet())
            if (e.getValue() instanceof Map<?, ?> t && t.get("shape") instanceof List<?> dims)
                tensors.put(e.getKey(), dims.stream().mapToLong(TextEncoders::positive).toArray());
        return namedShape(tensors);
    }

    /**
     * The shape a text encoder's tensors give it, named as Hugging Face's safetensors files name them, with their shapes
     * in safetensors' order (the slowest-varying first): the embedding table's width ({@code ...embed_tokens.weight}, its
     * second dimension) and the count of the language model's {@code layers.N} blocks. No architecture, as the names
     * give none. A safetensors file's shape, and a GGUF's that names its tensors so rather than as llama.cpp does and
     * whose metadata doesn't give its shape (#968). Empty without the embedding table or the blocks.
     */
    static Optional<Shape> namedShape(Map<String, long[]> tensors) {
        int width = 0;
        String prefix = null;
        for (var e : tensors.entrySet()) {
            if (!e.getKey().endsWith("embed_tokens.weight")) continue;
            if (e.getValue().length == 2) {
                width = positive(e.getValue()[1]);
                prefix = e.getKey().substring(0, e.getKey().length() - "embed_tokens.weight".length());
                break;
            }
        }
        if (width <= 0) return Optional.empty();
        Set<String> blocks = new HashSet<>();
        for (String key : tensors.keySet()) {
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
