package org.fornax4j.acestep;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Json;
import org.fornax4j.LocalModels;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Capability;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.internal.MeasuredSongs;
import org.fornax4j.internal.SongMemory.Lm;
import org.fornax4j.internal.Songs;

import java.io.ByteArrayOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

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
     * How far above its measured peak a set's size may be, each run sized at the song, lyrics and caption it made: 1.5, as
     * {@code Yue2MemoryTest}'s. The sets come to 1.03–1.09 times their largest peak (HIP's), the LM sets the most, for a
     * prompt as long as the lyric LM's context takes (1.1 GiB), where the runs' prompts were a caption and the lyrics;
     * 1.5 leaves room for a backend that holds less and fails a figure that has lost touch with what generating takes.
     * The lyrics the server takes are longer than any run's (up to 3.5 GiB more), as are its captions (under 0.5 GiB
     * more), so the provider's figure, which counts them, isn't held to the margin, only checked to be at least the
     * runs'.
     */
    static final double MARGIN = 1.5;

    /**
     * The lyric encoder's tokens in the benchmark's runs: fornax-bench's song request's lyrics
     * ({@code requests/acestep-rusty.json}, the catalogue runs' own not being recorded), at most one token a byte of
     * their UTF-8, and {@link AceStepMemory#LYRIC_PROMPT}.
     */
    static final long BENCH_LYRIC_TOKENS = benchTokens("lyrics", AceStepMemory.LYRIC_PROMPT);
    /** The text encoder's tokens in the benchmark's runs: the same request's caption, and {@link AceStepMemory#TEXT_PROMPT}. */
    static final long BENCH_TEXT_TOKENS = benchTokens("caption", AceStepMemory.TEXT_PROMPT);

    /** The bytes of this field of fornax-bench's song request, in UTF-8, and its template's tokens. */
    static long benchTokens(String field, int template) {
        try {
            String request = Files.readString(Path.of("../fornax-bench/src/main/resources/requests/acestep-rusty.json"));
            String text = (String) Json.get(Json.parse(request), field);
            return text.getBytes(StandardCharsets.UTF_8).length + template;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static final Lm LM_4B = new Lm(36, 8, 128, 2560, 9728, 217204);   // acestep-5Hz-lm-4B-Q8_0.gguf's acestep.config_json
    static final long LM_4B_EMBEDDINGS = 590_794_880;                  // its model.embed_tokens.weight, Q8_0
    // the DiTs' width, feed-forward width, layers and patch
    static final AceStepMemory.Shape TURBO = new AceStepMemory.Shape(null, 0, 2048, 6144, 24, 2, 512);   // acestep-v15-turbo
    static final AceStepMemory.Shape XL = new AceStepMemory.Shape(null, 0, 2560, 9728, 32, 2, 512);      // acestep-v15-xl-turbo

    /** Each catalogue ACE-Step set's shape, by its parts: the DiT's, and the LM's where it has one. */
    static final Map<String, AceStepMemory.Shape> SHAPES = Map.of(
            "ace-step-turbo", TURBO,
            "ace-step", withLm(TURBO),
            "ace-step-xl-turbo", XL,
            "ace-step-xl", withLm(XL));

    static AceStepMemory.Shape withLm(AceStepMemory.Shape dit) {
        return new AceStepMemory.Shape(LM_4B, LM_4B_EMBEDDINGS, dit.ditHidden(), dit.ditFfn(), dit.ditLayers(), dit.patch(),
                dit.vaeChunk());
    }

    /**
     * Every measured ACE-Step set's size (its files and its working memory for the song measured, 30 seconds, and the
     * benchmark's lyrics and caption, {@link #BENCH_LYRIC_TOKENS} and {@link #BENCH_TEXT_TOKENS}) is at least every
     * peak measured for it, and at most {@link #MARGIN} times the largest ({@link MeasuredSongs#check}). The provider
     * sizes a set for the server's longest song ({@link Songs#MAX_SECONDS}), lyrics ({@link AceStepMemory#lyricTokens})
     * and caption ({@link AceStepMemory#TEXT_TOKENS}), which no run measured: that adds the DiT's and the encoders'
     * activations, masks and kept tensors and the samples of 10 minutes, and is at least the measured figure.
     */
    @Test void aSetsSizeIsWithinTheMarginOfItsMeasuredPeak() throws Exception {
        assertTrue(BENCH_LYRIC_TOKENS > AceStepMemory.LYRIC_PROMPT, "the benchmark's lyrics");
        assertTrue(BENCH_TEXT_TOKENS > AceStepMemory.TEXT_PROMPT, "the benchmark's caption");
        MeasuredSongs.check(AceStepProvider.ENGINE, MARGIN, (id, seconds) -> {
            AceStepMemory.Shape shape = SHAPES.get(id);
            assertNotNull(shape, id + ": its headers' figures");
            return AceStepMemory.bytes(shape, seconds, BENCH_LYRIC_TOKENS, BENCH_TEXT_TOKENS);
        }, id -> AceStepMemory.largest(SHAPES.get(id)));
    }

    /**
     * Each term, by hand, for the set with the LM and a 30-second song: 750 latent frames, 375 DiT tokens; the text
     * encoder's for a caption and its template of 300 tokens, 1024 wide with a 3072-wide feed-forward and a causal mask;
     * the lyric encoder's for the lyrics asked for; and the encoder's states the DiT attends to, those lyrics, the
     * timbre's token and the caption, 400 + 1 + 300.
     */
    @Test void addsTheLmTheEncodersTheDitTheVaeAndTheSamples() {
        long lm = 2L * 36 * 2 * 128 * 8192 * 8 * 2 + LM_4B_EMBEDDINGS * (217204 - 151645) / 217204
                + 8192L * 4 * (2560 + 3 * 9728) + 8192L * 8192 * 2;
        long enc = 400 + 1 + 300;
        long dit = 375L * 4 * (2048 + 3 * 6144) + 375L * 375 * 2 + crossAttentionMask(375, enc) + kept(375, enc);
        long vae = 11L * 512 * 1920 * 128 * 4 / 2;
        long samples = 3L * 30 * 48_000 * 2 * 4;
        long text = 300L * 4 * (1024 + 3 * 3072) + 300L * 300 * 2;
        long lyrics = 400L * 4 * (2048 + 3 * 6144) + 400L * 400 * 2;
        assertEquals(lm + text + lyrics + dit + vae + samples, AceStepMemory.bytes(withLm(TURBO), 30, 400, 300));
        assertEquals(text + lyrics + dit + vae + samples, AceStepMemory.bytes(TURBO, 30, 400, 300), "no LM: none of its part");
        long short4 = text + lyrics + 50L * 4 * (2048 + 3 * 6144) + 50L * 50 * 2 + crossAttentionMask(50, enc) + kept(50, enc)
                + 11L * 100 * 1920 * 128 * 4 / 2 + 3L * 4 * 48_000 * 2 * 4;
        assertEquals(short4, AceStepMemory.bytes(TURBO, 4, 400, 300), "a song shorter than a tile: a tile of its own 100 frames");
    }

    /**
     * The longest caption the server takes, 2048 characters, is at most 6144 tokens and the template's 192: the text
     * encoder's activations and mask over them are 324 MiB, a few hundred, as {@link Songs#MAX_PROMPT} says.
     */
    @Test void theTextEncoderIsSizedForTheLongestCaption() {
        assertEquals(3 * 2048 + 192, AceStepMemory.TEXT_TOKENS);
        assertEquals(6336L * 4 * (1024 + 3 * 3072) + 6336L * 6336 * 2, AceStepMemory.textBytes(AceStepMemory.TEXT_TOKENS));
        assertEquals(324, AceStepMemory.textBytes(AceStepMemory.TEXT_TOKENS) >> 20);
    }

    /** The DiT's cross-attention mask, F16: the encoder's states by its tokens ({@code ca_mask [enc_S, S]}). */
    static long crossAttentionMask(long tokens, long enc) { return enc * tokens * 2; }

    /**
     * What the turbo DiT's graph keeps, F32: the encoder's states at its width, 2048, and over its tokens ten streams
     * 2048 wide: the first layer's self-attention's input and output, after it, after its cross-attention, after the
     * input projection, and after layers 0, 6, 12, 18 and 23.
     */
    static long kept(long tokens, long enc) { return enc * 2048 * 4 + tokens * 10 * 2048 * 4; }

    /**
     * At the caps, the cross-attention mask is the longest lyrics' and caption's by the longest song's DiT tokens (600
     * seconds: 15000 latent frames, 7500 tokens): 443 MiB without the LM, 208 MiB with it, the caption's share 87 MiB
     * of each. A DiT of fewer than 19 layers keeps fewer layers' streams.
     */
    @Test void theDitsCrossAttentionMaskIsTheLyricsAndTheCaptionsByItsTokens() {
        assertEquals(7500, AceStepMemory.ditTokens(TURBO, 600));
        assertEquals(24_640 + 1 + 6336, AceStepMemory.encoderTokens(AceStepMemory.lyricTokens(TURBO), AceStepMemory.TEXT_TOKENS));
        assertEquals(8256 + 1 + 6336, AceStepMemory.encoderTokens(AceStepMemory.lyricTokens(withLm(TURBO)), AceStepMemory.TEXT_TOKENS));
        assertEquals(443, crossAttentionMask(7500, 30_977) >> 20);
        assertEquals(208, crossAttentionMask(7500, 14_593) >> 20);
        assertEquals(87, crossAttentionMask(7500, 6144) >> 20);
        assertEquals(kept(7500, 30_977), AceStepMemory.ditKept(TURBO, 7500, 30_977));
        var shallow = new AceStepMemory.Shape(null, 0, 2048, 6144, 7, 2, 512);   // layers 0, 6: last is 6
        assertEquals(4L * (10 * 2048 + 5 * 7 * 2048), AceStepMemory.ditKept(shallow, 5, 10));
    }

    /**
     * The provider's figure is for the longest song and the longest lyrics and caption a set takes: lyrics without the
     * LM, 8192 characters at 3 bytes each, and 64; with it, what fits in its 8192-token context, and 64; the caption
     * 2048 characters at 3 bytes each, and 192.
     */
    @Test void theLargestIsTheLongestSongFromTheLongestLyricsAndCaption() {
        assertEquals(3 * 8192 + 64, AceStepMemory.lyricTokens(TURBO));
        assertEquals(8192 + 64, AceStepMemory.lyricTokens(withLm(TURBO)), "the LM's context bounds them");
        assertEquals(AceStepMemory.bytes(TURBO, 600, 24_640, 6336), AceStepMemory.largest(TURBO));
        assertEquals(AceStepMemory.bytes(withLm(XL), 600, 8256, 6336), AceStepMemory.largest(withLm(XL)));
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
                        "acestep-dit.feed_forward_length", 6144L, "acestep-dit.block_count", 24L, "acestep.patch_size", 2L));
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
            assertEquals(sizes.diskBytes() + AceStepMemory.largest(withLm(TURBO)), sizes.sizeBytes());
            assertEquals(sizes.sizeBytes(), p.models().stream().filter(m -> m.id().equals("ace-step")).findFirst().orElseThrow().sizeBytes(),
                    "as it lists it");
            var turbo = runtime.sizes("ace-step-turbo", Capability.SONG);   // the same files but the LM: none of its part
            assertEquals(turbo.diskBytes() + AceStepMemory.largest(TURBO), turbo.sizeBytes());

            Files.write(models.resolve("acestep-v15-turbo-Q8_0.gguf"), GgufHeaderTest.gguf("acestep-dit.embedding_length", 2048L));
            assertEquals(LocalRuntime.Sizes.UNKNOWN, runtime.sizes("ace-step", Capability.SONG), "a header without its figures");
            var why = assertThrows(IllegalStateException.class, () -> AceStepMemory.shape(f.files()));
            assertEquals("no acestep-dit.feed_forward_length in acestep-v15-turbo-Q8_0.gguf", why.getMessage());

            Files.write(models.resolve("acestep-v15-turbo-Q8_0.gguf"), GgufHeaderTest.gguf("acestep-dit.embedding_length", 2048L,
                    "acestep-dit.feed_forward_length", 6144L, "acestep-dit.block_count", 24L, "acestep.patch_size", 2L));
            Files.writeString(models.resolve("acestep-5Hz-lm-4B-Q8_0.gguf"), "not a GGUF");
            assertEquals(LocalRuntime.Sizes.UNKNOWN, runtime.sizes("ace-step", Capability.SONG), "an LM whose header can't be read");
            var unread = assertThrows(java.io.UncheckedIOException.class, () -> AceStepMemory.shape(f.files()));
            assertTrue(unread.getMessage().startsWith("acestep-5Hz-lm-4B-Q8_0.gguf: "), unread.getMessage());
            assertNotEquals(LocalRuntime.Sizes.UNKNOWN, runtime.sizes("ace-step-turbo", Capability.SONG), "a set without the LM");
        }
    }

    /** An LM is read for acestep.cpp, built for names past ggml's default of 64 bytes, not refused as llama.cpp would (#930). */
    @Test void anLmsNamesAreHeldToAcestepCppsLimit() throws Exception {
        Path dit = Files.write(dir.resolve("dit.gguf"), GgufHeaderTest.gguf("acestep-dit.embedding_length", 2048L,
                "acestep-dit.feed_forward_length", 6144L, "acestep-dit.block_count", 24L, "acestep.patch_size", 2L));
        Path lm = dir.resolve("lm.gguf");
        String config = "{\"num_hidden_layers\": 36, \"num_key_value_heads\": 8, \"head_dim\": 128, \"hidden_size\": 2560,"
                + " \"intermediate_size\": 9728, \"vocab_size\": 217204}";
        gguf(lm, GgufHeaderTest.gguf("general.architecture", "acestep-lm", "acestep.config_json", config),
                Map.of("model.embed_tokens.weight", 0L, "model.layers.0." + "x".repeat(100) + ".weight", 1024L), 1L << 20);
        assertEquals(1024, AceStepMemory.shape(Map.of("dit", dit, "lm", lm)).lmHeadBytes());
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
