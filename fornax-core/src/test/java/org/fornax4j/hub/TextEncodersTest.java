package org.fornax4j.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** {@link TextEncoders}: a replacement text encoder checked against an image set's own, from headers alone (#758). */
class TextEncodersTest {
    @TempDir Path dir;

    Path gguf(String name, String arch, long width, long layers) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf("general.architecture", arch,
                arch + ".embedding_length", width, arch + ".block_count", layers));
    }

    /** A safetensors header naming the tensors given (no data after it: the header is all a check reads). */
    Path safetensors(String name, String json) throws Exception {
        byte[] h = json.getBytes(StandardCharsets.UTF_8);
        var out = new ByteArrayOutputStream();
        out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(h.length).array());
        out.write(h);
        return Files.write(dir.resolve(name), out.toByteArray());
    }

    /** A Qwen3 4B's language model, as Comfy-Org's text encoders name it, with a vision tower whose blocks don't count. */
    Path qwen3Safetensors(String name, int width, int layers) throws Exception {
        var sb = new StringBuilder("{\"__metadata__\": {}, \"model.embed_tokens.weight\": {\"dtype\": \"BF16\", \"shape\": [151936, "
                + width + "], \"data_offsets\": [0, 0]}");
        for (int i = 0; i < layers; i++)
            sb.append(", \"model.layers.").append(i).append(".mlp.up_proj.weight\": {\"dtype\": \"BF16\", \"shape\": [1, 1], \"data_offsets\": [0, 0]}");
        sb.append(", \"visual.blocks.0.attn.weight\": {\"dtype\": \"BF16\", \"shape\": [1, 1], \"data_offsets\": [0, 0]}");
        return safetensors(name, sb.append('}').toString());
    }

    @Test void aGgufsShapeIsItsArchitectureWidthAndLayers() throws Exception {
        assertEquals(Optional.of(new TextEncoders.Shape("qwen3vl", 2560, 36)), TextEncoders.shape(gguf("vl.gguf", "qwen3vl", 2560, 36)));
    }

    @Test void aSafetensorsShapeIsItsEmbeddingWidthAndItsLanguageModelsBlocks() throws Exception {
        assertEquals(Optional.of(new TextEncoders.Shape(null, 2560, 36)), TextEncoders.shape(qwen3Safetensors("q.safetensors", 2560, 36)));
    }

    @Test void aFileOfNeitherKindOrWithoutTheKeysHasNoShape() throws Exception {
        assertEquals(Optional.empty(), TextEncoders.shape(Files.writeString(dir.resolve("x.gguf"), "not a model")));
        assertEquals(Optional.empty(), TextEncoders.shape(Files.write(dir.resolve("arch.gguf"),
                GgufHeaderTest.gguf("general.architecture", "qwen3vl"))));
        assertEquals(Optional.empty(), TextEncoders.shape(safetensors("none.safetensors", "{\"a.weight\": {\"shape\": [1, 2]}}")));
        assertEquals(Optional.empty(), TextEncoders.shape(safetensors("list.safetensors", "[1, 2]")));
    }

    @Test void aVisionLanguageModelsBlocksAreItsLanguageModelsAloneUnderANestedPrefix() throws Exception {
        // Qwen2.5-VL as transformers 4.52+ saves it: the language model and both towers under "model."
        var sb = new StringBuilder("{\"model.language_model.embed_tokens.weight\": {\"shape\": [152064, 3584]}");
        for (int i = 0; i < 28; i++) sb.append(", \"model.language_model.layers.").append(i).append(".mlp.up_proj.weight\": {\"shape\": [1, 1]}");
        for (int i = 0; i < 32; i++) sb.append(", \"model.visual.blocks.").append(i).append(".attn.qkv.weight\": {\"shape\": [1, 1]}");
        sb.append(", \"model.language_model.vision_tower.encoder.layers.40.weight\": {\"shape\": [1, 1]}");
        assertEquals(Optional.of(new TextEncoders.Shape(null, 3584, 28)), TextEncoders.shape(safetensors("vl.safetensors", sb.append('}').toString())));
    }

    @Test void anEmbeddingWidthThatIsntACountIsNoShape() throws Exception {
        for (String width : List.of("-8", "0", "1e30", "2147483648", "\"16\"", "null")) {
            String json = "{\"model.embed_tokens.weight\": {\"shape\": [32, " + width + "]}, \"model.layers.0.mlp.weight\": {\"shape\": [1, 1]}}";
            assertEquals(Optional.empty(), TextEncoders.shape(safetensors("w.safetensors", json)), "width " + width);
        }
        // the header's first embedding table is the one read, and its own blocks counted
        String later = "{\"a.embed_tokens.weight\": {\"shape\": [32, 16]}, \"a.layers.0.w\": {\"shape\": [1]}, "
                + "\"b.embed_tokens.weight\": {\"shape\": [32, 8]}, \"b.layers.0.w\": {\"shape\": [1]}, \"b.layers.1.w\": {\"shape\": [1]}}";
        assertEquals(Optional.of(new TextEncoders.Shape(null, 16, 1)), TextEncoders.shape(safetensors("later.safetensors", later)));
    }

    @Test void namedShapeReadsWidthAndCountsOnlyTheEmbeddingsOwnBlocks() {
        Map<String, long[]> t = new java.util.LinkedHashMap<>();
        t.put("model.embed_tokens.weight", new long[] {32, 16});
        t.put("model.layers.0.w", new long[] {1});
        t.put("model.layers.1.w", new long[] {1});
        t.put("vision.layers.0.w", new long[] {1});   // another tower's, not counted
        assertEquals(Optional.of(new TextEncoders.Shape(null, 16, 2)), TextEncoders.namedShape(t));
        t.remove("model.layers.0.w");
        t.remove("model.layers.1.w");
        assertEquals(Optional.empty(), TextEncoders.namedShape(t), "no blocks");
        assertEquals(Optional.empty(), TextEncoders.namedShape(Map.of("blk.0.w", new long[] {1})), "no embedding table");
        assertEquals(Optional.empty(), TextEncoders.namedShape(Map.of("model.embed_tokens.weight", new long[] {16})), "not a table");
    }

    @Test void aSafetensorsHeaderLengthOutOfRangeIsNoShape() throws Exception {
        for (long n : new long[] {-1, 0, TextEncoders.MAX_SAFETENSORS_HEADER + 1, Long.MAX_VALUE}) {
            byte[] b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putLong(n).putLong(0).array();
            assertEquals(Optional.empty(), TextEncoders.shape(Files.write(dir.resolve("bad.safetensors"), b)), "length " + n);
        }
        // a length past the file's end
        byte[] b = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(1000).put("{\"a\"".getBytes(StandardCharsets.UTF_8)).array();
        assertEquals(Optional.empty(), TextEncoders.shape(Files.write(dir.resolve("short.safetensors"), b)));
    }

    @Test void aGgufWithoutItsWidthOrDepthHasNoShape() throws Exception {
        assertEquals(Optional.empty(), TextEncoders.shape(Files.write(dir.resolve("w.gguf"),
                GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.block_count", 36L))));
        assertEquals(Optional.empty(), TextEncoders.shape(Files.write(dir.resolve("d.gguf"),
                GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.embedding_length", 2560L))));
    }

    @Test void theSameShapeFits() throws Exception {
        assertEquals(Optional.empty(), TextEncoders.mismatch(gguf("own.gguf", "qwen3vl", 2560, 36), gguf("fine-tune.gguf", "qwen3vl", 2560, 36)));
        // a safetensors encoder names no architecture, so a GGUF of the same width and depth fits it
        assertEquals(Optional.empty(), TextEncoders.mismatch(qwen3Safetensors("own.safetensors", 2560, 36), gguf("q.gguf", "qwen3", 2560, 36)));
    }

    @Test void anotherArchitectureWidthOrDepthIsRefusedNamingBoth() throws Exception {
        Path own = gguf("own.gguf", "qwen3vl", 2560, 36);
        String arch = TextEncoders.mismatch(own, gguf("text-only.gguf", "qwen3", 2560, 36)).orElseThrow();
        assertEquals("text-only.gguf doesn't fit in place of own.gguf: it is qwen3, 2560 wide, 36 layers, and the image "
                + "model was trained with qwen3vl, 2560 wide, 36 layers", arch);
        assertTrue(TextEncoders.mismatch(own, gguf("small.gguf", "qwen3vl", 2048, 28)).orElseThrow().contains("2048 wide, 28 layers"));
        assertTrue(TextEncoders.mismatch(qwen3Safetensors("own.safetensors", 2560, 36), gguf("8b.gguf", "qwen3", 4096, 36)).isPresent());
    }

    @Test void aReplacementThatCantBeReadIsRefusedAndAnUnreadableOwnChecksNothing() throws Exception {
        Path own = gguf("own.gguf", "qwen3vl", 2560, 36);
        String why = TextEncoders.mismatch(own, Files.writeString(dir.resolve("notes.txt"), "hello")).orElseThrow();
        assertTrue(why.startsWith("notes.txt isn't a text encoder Fornax4j can read"), why);
        assertEquals(Optional.empty(), TextEncoders.mismatch(Files.writeString(dir.resolve("odd.bin"), "?"), own));
    }

    /** A GGUF of this shape in a snapshot of {@code repo}, with {@code card} as the snapshot's README (null for none). */
    Path pulled(String repo, String arch, long width, long layers, String card) throws Exception {
        Path snap = Files.createDirectories(dir.resolve("hub/models--" + repo.replace("/", "--") + "/snapshots/" + "c".repeat(40)));
        if (card != null) Files.writeString(snap.resolve(ModelCard.FILE), card);
        return Files.write(snap.resolve("enc-Q4_K_M.gguf"), GgufHeaderTest.gguf("general.architecture", arch,
                arch + ".embedding_length", width, arch + ".block_count", layers, "tokenizer.ggml.model", "gpt2"));
    }

    static final String CARD = "---\npipeline_tag: text-to-image\ntags:\n- text-encoder\nbase_model: Qwen/Qwen3-VL-4B-Instruct\n---\n";

    static List<String> ids(Optional<List<ModelSet>> sets) { return sets.orElseThrow().stream().map(ModelSet::id).toList(); }

    /**
     * A language model whose card says it is a text encoder for image models is named for the image sets its shape fits
     * (#758): only those whose own encoder is its own model, by the architecture the catalogue records for each, so a
     * Qwen3-VL fine-tune isn't named for FLUX.2's Qwen3 of the same width and depth.
     */
    @Test void aCardsTextEncoderIsNamedForTheImageSetsItsShapeFits() throws Exception {
        assertEquals(List.of("flux3-klein"), ids(TextEncoders.imageSets(pulled("a/Klein-TE-GGUF", "qwen3vl", 2560, 36, CARD))));
        assertEquals(List.of("ernie-image-turbo"), ids(TextEncoders.imageSets(pulled("b/Ernie-TE-GGUF", "mistral3", 3072, 26, CARD))));
        assertEquals(List.of("qwen-image", "qwen-image-edit"), ids(TextEncoders.imageSets(pulled("c/Qwen-TE-GGUF", "qwen2vl", 3584, 28, CARD))));
        // a Qwen3 4B text model is FLUX.2 [klein]'s and Z-Image's, not FLUX 3's qwen3vl
        assertEquals(List.of("flux2-klein", "z-image-turbo"), ids(TextEncoders.imageSets(pulled("d/Q3-TE-GGUF", "qwen3", 2560, 36, CARD))));
    }

    @Test void aCardsTextEncoderOfNoSetsShapeFitsNone() throws Exception {
        assertEquals(Optional.of(List.of()), TextEncoders.imageSets(pulled("a/Small-TE-GGUF", "qwen3", 1024, 28, CARD)));
        Path snap = pulled("a/Odd-TE-GGUF", "qwen3", 1024, 28, CARD).getParent();
        assertEquals(Optional.of(List.of()), TextEncoders.imageSets(Files.writeString(snap.resolve("odd.gguf"), "no header")),
                "a shape that can't be read fits nothing: never guessed");
    }

    @Test void withoutACardThatSaysTextEncoderAndAnImagePipelineItIsNone() throws Exception {
        assertEquals(Optional.empty(), TextEncoders.imageSets(pulled("a/NoCard-GGUF", "qwen3vl", 2560, 36, null)));
        assertEquals(Optional.empty(), TextEncoders.imageSets(pulled("a/Chat-GGUF", "qwen3vl", 2560, 36,
                "---\npipeline_tag: text-generation\ntags: [text-encoder]\n---\n")));
        assertEquals(Optional.empty(), TextEncoders.imageSets(pulled("a/Image-GGUF", "qwen3vl", 2560, 36,
                "---\npipeline_tag: text-to-image\ntags: [flux]\n---\n")));
        assertEquals(Optional.empty(), TextEncoders.imageSets(gguf("loose.gguf", "qwen3vl", 2560, 36)), "in no snapshot: no card");
    }

    @Test void aHeaderAlreadyReadIsUsed() throws Exception {
        Path f = pulled("a/Klein-TE-GGUF", "qwen3vl", 2560, 36, CARD);
        var header = java.util.Map.<String, Object>of("general.architecture", "mistral3", "mistral3.embedding_length", 3072L,
                "mistral3.block_count", 26L);
        assertEquals(List.of("ernie-image-turbo"), ids(TextEncoders.imageSets(f, header)));
        assertEquals(List.of("flux3-klein"), ids(TextEncoders.imageSets(f, java.util.Map.of())),
                "an empty header: read from the file");
    }

    @Test void aRefusalSaysWhatTheSetNeeds() throws Exception {
        Path own = gguf("own.gguf", "qwen3vl", 2560, 36);
        assertEquals(Optional.empty(), TextEncoders.refusal("flux3-klein", own, gguf("same.gguf", "qwen3vl", 2560, 36)));
        assertEquals("small.gguf doesn't fit in place of own.gguf: it is qwen3vl, 2048 wide, 28 layers, and the image model "
                + "was trained with qwen3vl, 2560 wide, 36 layers. flux3-klein needs a text encoder of the model it was "
                + "trained with, or a fine-tune of it.",
                TextEncoders.refusal("flux3-klein", own, gguf("small.gguf", "qwen3vl", 2048, 28)).orElseThrow());
    }

    /**
     * A request's text encoder is found on disk alone, the Hub never asked: a path, a reference the cache has, a chat
     * model's alias whose files are here; anything else is empty, and an alias of another kind is refused (#758).
     */
    @Test void aTextEncoderIsFoundOnDiskAlone() throws Exception {
        Path cache = dir.resolve("hf"), folder = dir.resolve("models");
        // offline over a cache of its own: a name that reached the Hub would fail, not come back empty
        FornaxHub hub = FornaxHub.builder().cacheRoot(cache).modelFolders(new ModelFolders(List.of(folder))).offline(true)
                .token(null).build();
        Path file = gguf("enc.gguf", "qwen3", 2560, 36);
        assertEquals(Optional.of(file), TextEncoders.onDisk(file.toString(), hub));
        assertEquals(Optional.empty(), TextEncoders.onDisk(dir.resolve("gone.gguf").toString(), hub));
        assertEquals(Optional.empty(), TextEncoders.cached(file.toString(), hub), "cached: never a path, though it is there");
        assertEquals(Optional.empty(), TextEncoders.onDisk("someone/enc-GGUF:Q8_0", hub), "not in the cache");
        Path snap = Files.createDirectories(cache.resolve("models--someone--enc-GGUF/snapshots/0123456789abcdef0123456789abcdef01234567"));
        Path cached = Files.copy(file, snap.resolve("enc-Q8_0.gguf"));
        assertEquals(Optional.of(cached), TextEncoders.onDisk("someone/enc-GGUF:Q8_0", hub));
        assertEquals(Optional.of(cached), TextEncoders.cached("someone/enc-GGUF:Q8_0", hub));
        assertEquals(Optional.empty(), TextEncoders.onDisk("someone/enc-GGUF@main:Q8_0", hub), "a branch needs the Hub");
        assertEquals(Optional.of(cached), TextEncoders.cached("someone/enc-GGUF@0123456789abcdef0123456789abcdef01234567:Q8_0", hub),
                "a commit is read from its own snapshot");
        assertEquals(Optional.empty(), TextEncoders.cached("someone/enc-GGUF@" + "f".repeat(40) + ":Q8_0", hub), "another commit");
        assertEquals(Optional.empty(), TextEncoders.onDisk("qwen3-vl-4b", hub), "a chat model not downloaded");
        for (var part : ModelCatalog.require("qwen3-vl-4b").parts())
            Files.write(Files.createDirectories(folder).resolve(part.primary().file()), GgufHeaderTest.gguf("general.architecture", "qwen3vl"));
        Path gguf = TextEncoders.onDisk("qwen3-vl-4b", hub).orElseThrow();
        assertEquals(folder.resolve(ModelCatalog.require("qwen3-vl-4b").part("gguf").orElseThrow().primary().file()), gguf);
        var image = assertThrows(IllegalArgumentException.class, () -> TextEncoders.onDisk("flux2-klein", hub));
        assertTrue(image.getMessage().startsWith("flux2-klein is an image model, not a text encoder"), image.getMessage());
        assertEquals(Optional.empty(), TextEncoders.onDisk("no such thing", hub));
        assertFalse(Files.exists(cache.resolve("models--other")), "nothing fetched");
    }

    /** What cached takes, read from the name alone: an alias or a reference, never a path (#813). */
    @Test void aCachedModelIsNamedByAliasOrReferenceAlone() {
        assertTrue(TextEncoders.namesCachedModel("qwen3-vl-4b"));
        assertTrue(TextEncoders.namesCachedModel("someone/enc-GGUF:Q8_0"));
        assertFalse(TextEncoders.namesCachedModel(dir.resolve("enc.gguf").toString()));
        assertFalse(TextEncoders.namesCachedModel("no such thing"));
    }
}
