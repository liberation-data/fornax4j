package org.fornax4j;

import org.fornax4j.ModelNeeds.File;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ModelNeedsTest {
    static final long GB = 1L << 30;

    /**
     * Two sets that share a VAE, as image sets do, in catalog.json's shape; a small one and a big one, with ids of the
     * real catalogue's, so that checkModels takes GpuMemoryConditionTest's fixtures, but sizes of their own.
     */
    static final String JSON = """
            {"models": [
              {"id": "qwen3-0.6b", "aliases": ["tiny"], "memory": {"bytes": %d, "note": "peak measured"},
               "files": [{"repo": "org/small", "file": "small.gguf", "revision": "r1", "bytes": %d}]},
              {"id": "qwen3-coder-30b", "aliases": [], "memory": {"bytes": %d, "note": "peak measured"},
               "files": [{"repo": "org/big", "file": "big.gguf", "revision": "r2", "bytes": %d},
                         {"repo": "org/shared", "file": "vae.safetensors", "revision": "r3", "bytes": %d}]},
              {"id": "other", "aliases": [], "memory": {"bytes": %d, "note": "estimate"},
               "files": [{"repo": "org/other", "file": "other.gguf", "revision": "r4", "bytes": %d},
                         {"repo": "org/shared", "file": "vae.safetensors", "revision": "r3", "bytes": %d}]}
            ]}
            """.formatted(2 * GB, GB / 2, 20 * GB, 10 * GB, GB, 6 * GB, 4 * GB, GB);

    /** The cache has the files of one repo outside the catalogue, of 5 GB each. */
    static final ModelNeeds NEEDS = ModelNeeds.parse(JSON,
            (repo, path) -> repo.equals("org/cached") ? OptionalLong.of(5 * GB) : OptionalLong.empty());

    static ModelNeeds.Need need(String... entries) { return NEEDS.need(Set.of(entries)); }

    @Test
    void aSetNamedByItsIdOrAliasNeedsWhatTheCatalogueSays() {
        var n = need("TINY");
        assertEquals(2 * GB, n.bytes());
        assertEquals("qwen3-0.6b (peak measured)", n.why());
        assertEquals(n, need("qwen3-0.6b"));
    }

    @Test
    void aSetsLargestFileIsTheSet() {
        assertEquals(20 * GB, need("org/big/big.gguf").bytes());
        // the shared VAE alone is no set's: its size, times the estimate's factor
        var vae = need("org/shared/vae.safetensors");
        assertEquals(List.of(), vae.sets());
        assertEquals(Math.round(GB * ModelNeeds.ESTIMATE_FACTOR), vae.bytes());
    }

    @Test
    void theLargestIsWhatItNeedsNotTheSum() {
        assertEquals(20 * GB, need("qwen3-0.6b", "qwen3-coder-30b").bytes());
        // files outside the catalogue: one repo's together, from the cache's sizes, times the factor
        var n = need("qwen3-0.6b", "org/cached/a.gguf", "org/cached/sub/b.gguf");
        assertEquals(Math.round(10 * GB * ModelNeeds.ESTIMATE_FACTOR), n.bytes());
        assertTrue(n.why().contains("org/cached"), n.why());
    }

    @Test
    void filesOfUnknownSizeMakeANeedUnknownOrAtLeast() {
        var unknown = need("org/nowhere/x.gguf");
        assertFalse(unknown.known());
        assertTrue(unknown.why().contains("org/nowhere/x.gguf"), unknown.why());
        var atLeast = need("qwen3-0.6b", "org/nowhere/x.gguf");
        assertTrue(atLeast.known() && atLeast.atLeast());
        assertEquals(2 * GB, atLeast.bytes());
    }

    @Test
    void nothingDeclaredNeedsNothing() {
        assertEquals(0, NEEDS.need(Set.of()).bytes());
        assertTrue(NEEDS.need(Set.of()).known());
    }

    @Test
    void aNameTheCatalogueHasntGotIsRefused() {
        assertEquals(Optional.empty(), NEEDS.problem("tiny"));
        assertEquals(Optional.empty(), NEEDS.problem("org/repo/file.gguf"));
        assertTrue(NEEDS.problem("smal").orElseThrow().contains("\"smal\""));
        assertTrue(NEEDS.problem("org/repo").isPresent(), "a repo isn't a file");
        var e = assertThrows(IllegalArgumentException.class, () -> need("smal"));
        assertTrue(e.getMessage().contains("smal"), e.getMessage());
    }

    @Test
    void theDownloadsAreEverySetsFilesAndTheRest() {
        var n = need("qwen3-0.6b", "org/cached/a.gguf", "org/shared/vae.safetensors");
        assertEquals(Map.of(new File("org/small", "small.gguf"), "r1", new File("org/cached", "a.gguf"), "-",
                        new File("org/shared", "vae.safetensors"), "r3"),
                NEEDS.downloads(n).entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                        e -> e.getValue() == null ? "-" : e.getValue())));
    }

    /** The factor is CatalogPage's: every estimate in catalog.json is the download times it. */
    @Test
    @SuppressWarnings("unchecked")
    void theEstimateFactorIsTheCataloguesOwn() throws Exception {
        Path catalog = Path.of(System.getProperty("fornax.repo"), "website/src/data/catalog.json");
        int estimates = 0;
        for (Object m : (List<Object>) Json.get(Json.parse(Files.readString(catalog)), "models")) {
            if (!"estimate".equals(Json.get(m, "memory", "basis"))) continue;
            estimates++;
            long download = ((Number) Json.get(m, "downloadBytes")).longValue();
            assertEquals(Math.round(download * ModelNeeds.ESTIMATE_FACTOR), ((Number) Json.get(m, "memory", "bytes")).longValue(),
                    String.valueOf(Json.get(m, "id")));
        }
        assertTrue(estimates > 0);
        // and the real catalogue reads: the 20B chat model needs what was measured
        var real = ModelNeeds.read(catalog, (r, p) -> OptionalLong.empty());
        assertTrue(real.need(Set.of("gpt-oss-20b")).why().startsWith("gpt-oss-20b (peak measured"));
    }
}
