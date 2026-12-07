package org.liberationdata.fornax.acestep;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalModels;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.GgufHeaderTest;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.internal.MeasuredSongs;
import org.liberationdata.fornax.internal.SongMemory.Lm;
import org.liberationdata.fornax.internal.Songs;

import java.io.ByteArrayOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An ACE-Step set's working memory ({@link AceStepMemory}) against what the catalogue benchmarks measured, and as the
 * provider lists it, with no model or engine: the sets' file bytes are catalog.json's, their headers' figures the ones
 * below ({@code AceStepMemoryIT} checks them against the real files where they're downloaded).
 */
class AceStepMemoryTest {
    @TempDir Path dir;
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    /**
     * How far above its measured peak a set's size may be. The figure counts what the benchmark's runs didn't use: a
     * prompt as long as the lyric LM's context takes (1.1 GiB of an LM set's figure; the runs' prompts were a caption
     * and the lyrics the LM wrote), and HIP's pooled half-precision temporaries, which Vulkan's runs don't have
     * (Vulkan measured up to 1.1 GiB less). Over 30 seconds of song, the sets come to 1.02–1.09 times their largest
     * peak; 1.5 leaves room for that and fails a figure that has lost touch with what generating takes.
     */
    static final double MARGIN = 1.5;

    static final Lm LM_4B = new Lm(36, 8, 128, 2560, 9728, 217204);   // acestep-5Hz-lm-4B-Q8_0.gguf's acestep.config_json
    static final long LM_4B_EMBEDDINGS = 590_794_880;                  // its model.embed_tokens.weight, Q8_0
    static final AceStepMemory.Shape TURBO = new AceStepMemory.Shape(null, 0, 2048, 6144, 2, 512);   // acestep-v15-turbo
    static final AceStepMemory.Shape XL = new AceStepMemory.Shape(null, 0, 2560, 9728, 2, 512);      // acestep-v15-xl-turbo

    /** Each catalogue ACE-Step set's shape, by its parts: the DiT's, and the LM's where it has one. */
    static final Map<String, AceStepMemory.Shape> SHAPES = Map.of(
            "ace-step-turbo", TURBO,
            "ace-step", withLm(TURBO),
            "ace-step-xl-turbo", XL,
            "ace-step-xl", withLm(XL));

    static AceStepMemory.Shape withLm(AceStepMemory.Shape dit) {
        return new AceStepMemory.Shape(LM_4B, LM_4B_EMBEDDINGS, dit.ditHidden(), dit.ditFfn(), dit.patch(), dit.vaeChunk());
    }

    /**
     * Every measured ACE-Step set's size (its files and its working memory for the song measured, 30 seconds) is at
     * least every peak measured for it, and at most {@link #MARGIN} times the largest. The provider sizes a set for
     * the server's longest song ({@link Songs#MAX_SECONDS}), which no run measured: that adds the DiT's activations and
     * the samples of 10 minutes, and is at least the measured song's figure.
     */
    @Test void aSetsSizeIsWithinTheMarginOfItsMeasuredPeak() throws Exception {
        List<MeasuredSongs.Measured> sets = MeasuredSongs.of(AceStepProvider.ENGINE);
        assertEquals(catalogueSets(), sets.stream().map(MeasuredSongs.Measured::id).collect(Collectors.toSet()),
                "every catalogue ACE-Step set measured");
        for (var m : sets) {
            AceStepMemory.Shape shape = SHAPES.get(m.id());
            assertNotNull(shape, m.id() + ": its headers' figures");
            int longest = 0;
            for (var run : m.runs()) {
                long size = m.fileBytes() + AceStepMemory.bytes(shape, run.seconds());
                System.out.printf(Locale.ROOT, "%s %s/%s: files %.2f GiB, %s %.2f GiB, size %.2f GiB (%.3f)%n", m.id(),
                        run.profile(), run.backend(), gib(m.fileBytes()), run.metric(), gib(run.peakBytes()), gib(size),
                        (double) size / run.peakBytes());
                assertTrue(size >= run.peakBytes(), m.id() + " on " + run.backend() + ": " + gib(size) + " GiB under its peak");
                longest = Math.max(longest, run.seconds());
            }
            long size = m.fileBytes() + AceStepMemory.bytes(shape, longest);
            assertTrue(size <= MARGIN * m.peakBytes(), m.id() + ": " + gib(size) + " GiB, over " + MARGIN + " times its peak");
            long served = m.fileBytes() + AceStepMemory.bytes(shape, Songs.MAX_SECONDS);
            System.out.printf(Locale.ROOT, "%s: %.2f GiB for %d s, as the provider sizes it%n", m.id(), gib(served), Songs.MAX_SECONDS);
            assertTrue(served >= size, m.id());
        }
    }

    static Set<String> catalogueSets() {
        return ModelCatalog.all().stream().filter(s -> s.kind() == ModelSet.Kind.SONG && s.engine().equals(AceStepProvider.ENGINE))
                .map(ModelSet::id).collect(Collectors.toSet());
    }

    static double gib(long bytes) { return bytes / (double) (1L << 30); }

    /** Each term, by hand, for the set with the LM and a 30-second song: 750 latent frames, 375 DiT tokens. */
    @Test void addsTheLmTheDitTheVaeAndTheSamples() {
        long lm = 2L * 36 * 2 * 128 * 8192 * 8 * 2 + LM_4B_EMBEDDINGS * (217204 - 151645) / 217204
                + 8192L * 4 * (2560 + 3 * 9728) + 8192L * 8192 * 2;
        long dit = 375L * 4 * (2048 + 3 * 6144) + 375L * 375 * 2;
        long vae = 11L * 512 * 1920 * 128 * 4 / 2;
        long samples = 3L * 30 * 48_000 * 2 * 4;
        assertEquals(lm + dit + vae + samples, AceStepMemory.bytes(withLm(TURBO), 30));
        assertEquals(dit + vae + samples, AceStepMemory.bytes(TURBO, 30), "no LM: none of its part");
        long short4 = 50L * 4 * (2048 + 3 * 6144) + 50L * 50 * 2 + 11L * 100 * 1920 * 128 * 4 / 2 + 3L * 4 * 48_000 * 2 * 4;
        assertEquals(short4, AceStepMemory.bytes(TURBO, 4), "a song shorter than a tile: a tile of its own 100 frames");
    }

    @Test void theTileIsFornaxsUnlessTheEnvironmentSetsOne() {
        assertEquals(512, AceStepMemory.chunk(null));
        assertEquals(256, AceStepMemory.chunk(" 256 "));
        assertEquals(512, AceStepMemory.chunk("0"));
        assertEquals(512, AceStepMemory.chunk("lots"));
    }

    /**
     * The provider sizes a set on disk at its files and its working memory for the longest song, from the files'
     * headers, without loading it: as {@code GET /v1/models} lists it and a load claims it.
     */
    @Test void theProviderSizesASetByItsHeadersForTheLongestSong() throws Exception {
        Path models = dir.resolve("models");
        Files.createDirectories(models);
        for (var p : ModelCatalog.require("ace-step").parts()) {
            Path f = models.resolve(p.primary().file());
            switch (p.role()) {
                case "lm" -> {
                    String config = "{\"num_hidden_layers\": 36, \"num_key_value_heads\": 8, \"head_dim\": 128, \"hidden_size\": 2560,"
                            + " \"intermediate_size\": 9728, \"vocab_size\": 217204}";
                    // its embeddings first, then a layer's tensor after them
                    gguf(f, GgufHeaderTest.gguf("general.architecture", "acestep-lm", "acestep.config_json", config),
                            Map.of("model.embed_tokens.weight", 0L, "model.layers.0.input_layernorm.weight", LM_4B_EMBEDDINGS), 1L << 30);
                }
                case "dit" -> Files.write(f, GgufHeaderTest.gguf("acestep-dit.embedding_length", 2048L,
                        "acestep-dit.feed_forward_length", 6144L, "acestep.patch_size", 2L));
                default -> Files.write(f, new byte[] {1});
            }
        }
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(models)))
                .offline(true).token(null).build();
        LocalRuntime runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        try (var p = new AceStepProvider(shared)) {
            var sizes = runtime.sizes("ace-step", Capability.SONG);
            LocalModels.Found f = runtime.models().findDownloaded("ace-step", Capability.SONG);
            assertEquals(LocalModels.diskBytes(f), sizes.diskBytes());
            assertEquals(sizes.diskBytes() + AceStepMemory.bytes(withLm(TURBO), Songs.MAX_SECONDS), sizes.sizeBytes());
            assertEquals(sizes.sizeBytes(), p.models().stream().filter(m -> m.id().equals("ace-step")).findFirst().orElseThrow().sizeBytes(),
                    "as it lists it");
            var turbo = runtime.sizes("ace-step-turbo", Capability.SONG);   // the same files but the LM: none of its part
            assertEquals(turbo.diskBytes() + AceStepMemory.bytes(TURBO, Songs.MAX_SECONDS), turbo.sizeBytes());

            Files.write(models.resolve("acestep-v15-turbo-Q8_0.gguf"), GgufHeaderTest.gguf("acestep-dit.embedding_length", 2048L));
            assertEquals(LocalRuntime.Sizes.UNKNOWN, runtime.sizes("ace-step", Capability.SONG), "a header without its figures");
            var why = assertThrows(IllegalStateException.class, () -> AceStepMemory.shape(f.files()));
            assertEquals("no acestep-dit.feed_forward_length in acestep-v15-turbo-Q8_0.gguf", why.getMessage());
        }
    }

    /**
     * A GGUF of this header with these tensors (one dimension each, Q8_0, at these offsets into the data), the file
     * made {@code length} long without writing it (sparse).
     */
    static void gguf(Path file, byte[] header, Map<String, Long> tensors, long length) throws Exception {
        var out = new ByteArrayOutputStream();
        out.writeBytes(header);
        byte[] b = out.toByteArray();
        ByteBuffer.wrap(b, 8, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(tensors.size());
        out.reset();
        out.writeBytes(b);
        for (var t : tensors.entrySet()) {
            byte[] name = t.getKey().getBytes(StandardCharsets.UTF_8);
            out.writeBytes(le(8).putLong(name.length).array());
            out.writeBytes(name);
            out.writeBytes(le(4).putInt(1).array());
            out.writeBytes(le(8).putLong(1).array());
            out.writeBytes(le(4).putInt(8).array());
            out.writeBytes(le(8).putLong(t.getValue()).array());
        }
        Files.write(file, out.toByteArray());
        try (var f = new RandomAccessFile(file.toFile(), "rw")) { f.setLength(length); }
    }

    private static ByteBuffer le(int n) { return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN); }
}
