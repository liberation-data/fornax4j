package org.liberationdata.fornax.yue2;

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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A YuE2 set's working memory ({@link Yue2Memory}) against what the catalogue benchmarks measured, and as the provider
 * lists it, with no model or engine: the set's file bytes are catalog.json's, its header's figures the ones below
 * ({@code Yue2MemoryIT} checks them against the real file where it's downloaded).
 */
class Yue2MemoryTest {
    @TempDir Path dir;
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    /**
     * How far above its measured peak the set's size may be: as {@code AceStepMemoryTest}'s, 1.5. Most of the gap is
     * the AR half's prefill of a whole context, 24576 tokens (3 GiB), where the run's prompt was a style and lyrics;
     * without it the set comes to 1.01 times its peak, with it 1.38.
     */
    static final double MARGIN = 1.5;

    /** YuE2-3B-Q8_0.gguf's yue2.config_json. */
    static final Lm YUE2_3B = new Lm(28, 8, 128, 2048, 6144, 184704);
    static final Map<String, Lm> SHAPES = Map.of("yue2", YUE2_3B);

    /**
     * Every measured YuE2 set's size (its files and its working memory for the song measured, 30 seconds) is at least
     * every peak measured for it, and at most {@link #MARGIN} times the largest. The provider sizes it for the
     * server's longest song ({@link Songs#MAX_SECONDS}), which no run measured: that adds the NAR's chunk and the
     * samples of 10 minutes, and is at least the measured song's figure.
     */
    @Test void theSetsSizeIsWithinTheMarginOfItsMeasuredPeak() throws Exception {
        List<MeasuredSongs.Measured> sets = MeasuredSongs.of(Yue2Provider.ENGINE);
        assertEquals(ModelCatalog.all().stream().filter(s -> s.kind() == ModelSet.Kind.SONG && s.engine().equals(Yue2Provider.ENGINE))
                .map(ModelSet::id).collect(Collectors.toSet()), sets.stream().map(MeasuredSongs.Measured::id).collect(Collectors.toSet()),
                "every catalogue YuE2 set measured");
        for (var m : sets) {
            Lm shape = SHAPES.get(m.id());
            assertNotNull(shape, m.id() + ": its header's figures");
            int longest = 0;
            for (var run : m.runs()) {
                long size = m.fileBytes() + Yue2Memory.bytes(shape, run.seconds());
                System.out.printf(Locale.ROOT, "%s %s/%s: files %.2f GiB, %s %.2f GiB, size %.2f GiB (%.3f)%n", m.id(),
                        run.profile(), run.backend(), gib(m.fileBytes()), run.metric(), gib(run.peakBytes()), gib(size),
                        (double) size / run.peakBytes());
                assertTrue(size >= run.peakBytes(), m.id() + " on " + run.backend() + ": " + gib(size) + " GiB under its peak");
                longest = Math.max(longest, run.seconds());
            }
            long size = m.fileBytes() + Yue2Memory.bytes(shape, longest);
            assertTrue(size <= MARGIN * m.peakBytes(), m.id() + ": " + gib(size) + " GiB, over " + MARGIN + " times its peak");
            long served = m.fileBytes() + Yue2Memory.bytes(shape, Songs.MAX_SECONDS);
            System.out.printf(Locale.ROOT, "%s: %.2f GiB for %d s, as the provider sizes it%n", m.id(), gib(served), Songs.MAX_SECONDS);
            assertTrue(served >= size, m.id());
        }
    }

    static double gib(long bytes) { return bytes / (double) (1L << 30); }

    /** Each term, by hand, for a 30-second song (750 frames) and a 10-minute one, whose chunk is half the context. */
    @Test void addsTheCacheBothHalvesTheVaeAndTheSamples() {
        long kv = 28L * 2 * 128 * 24576 * 8 * 2;
        long ar = 24576L * 4 * (2048 + 3 * 6144) + 24576L * 24576 * 2;
        long nar30 = 750L * 4 * (2048 + 3 * 6144) + 24576L * 750 * 2;
        long vae = 11L * 544 * 1920 * 64 * 4 / 2;
        assertEquals(kv + ar + nar30 + vae + 3L * 30 * 48_000 * 2 * 4, Yue2Memory.bytes(YUE2_3B, 30));
        long nar600 = 12286L * 4 * (2048 + 3 * 6144) + 24576L * 12286 * 2;
        assertEquals(kv + ar + nar600 + vae + 3L * 600 * 48_000 * 2 * 4, Yue2Memory.bytes(YUE2_3B, 600));
    }

    /**
     * The provider sizes the set on disk at its files and its working memory for the longest song, from the model's
     * header, without loading it: as {@code GET /v1/models} lists it and a load claims it.
     */
    @Test void theProviderSizesTheSetByItsHeaderForTheLongestSong() throws Exception {
        Path models = dir.resolve("models");
        Files.createDirectories(models);
        String config = "{\"num_hidden_layers\": 28, \"num_attention_heads\": 16, \"num_key_value_heads\": 8, \"head_dim\": 128,"
                + " \"hidden_size\": 2048, \"intermediate_size\": 6144, \"vocab_size\": 184704, \"max_position_embeddings\": 24576}";
        for (var p : ModelCatalog.require("yue2").parts())
            Files.write(models.resolve(p.primary().file()), p.role().equals("model")
                    ? GgufHeaderTest.gguf("general.architecture", "yue2", "yue2.config_json", config) : new byte[] {1});
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(models)))
                .offline(true).token(null).build();
        LocalRuntime runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        try (var p = new Yue2Provider(shared)) {
            var sizes = runtime.sizes("yue2", Capability.SONG);
            LocalModels.Found f = runtime.models().findDownloaded("yue2", Capability.SONG);
            assertEquals(LocalModels.diskBytes(f), sizes.diskBytes());
            assertEquals(sizes.diskBytes() + Yue2Memory.bytes(YUE2_3B, Songs.MAX_SECONDS), sizes.sizeBytes());
            assertEquals(sizes.sizeBytes(), p.models().getFirst().sizeBytes(), "as it lists it");

            Files.write(models.resolve("YuE2-3B-Q8_0.gguf"), GgufHeaderTest.gguf("general.architecture", "yue2"));
            assertEquals(LocalRuntime.Sizes.UNKNOWN, runtime.sizes("yue2", Capability.SONG), "a header without its config");
            var why = assertThrows(IllegalStateException.class, () -> Yue2Memory.shape(f.files()));
            assertEquals("YuE2-3B-Q8_0.gguf: no yue2.config_json in its header", why.getMessage());
            assertEquals(Set.of("model", "vae"), f.files().keySet());
        }
    }
}
