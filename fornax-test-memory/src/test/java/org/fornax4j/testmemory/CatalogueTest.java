package org.fornax4j.testmemory;

import org.fornax4j.Json;
import org.fornax4j.testmemory.Catalogue.File;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CatalogueTest {
    static final long GB = 1L << 30;

    /** Two sets that share a VAE, as image sets do, in catalog.json's shape. */
    static final String JSON = """
            {"models": [
              {"id": "small", "aliases": ["tiny"], "memory": {"bytes": %d, "note": "peak measured"},
               "files": [{"repo": "org/small", "file": "small.gguf", "revision": "r1", "bytes": %d}]},
              {"id": "big", "aliases": [], "memory": {"bytes": %d, "note": "peak measured"},
               "files": [{"repo": "org/big", "file": "big.gguf", "revision": "r2", "bytes": %d},
                         {"repo": "org/shared", "file": "vae.safetensors", "revision": "r3", "bytes": %d}]},
              {"id": "other", "aliases": [], "memory": {"bytes": %d, "note": "estimate"},
               "files": [{"repo": "org/other", "file": "other.gguf", "revision": "r4", "bytes": %d},
                         {"repo": "org/shared", "file": "vae.safetensors", "revision": "r3", "bytes": %d}]}
            ]}
            """.formatted(2 * GB, GB / 2, 20 * GB, 10 * GB, GB, 6 * GB, 4 * GB, GB);

    /** The cache has one file outside the catalogue, of 5 GB. */
    static final Catalogue CATALOGUE = Catalogue.parse(JSON,
            (repo, path) -> repo.equals("org/cached") ? OptionalLong.of(5 * GB) : OptionalLong.empty());

    static Catalogue.Need need(Set<String> strings, File... files) { return CATALOGUE.need(strings, Set.of(files)); }

    @Test
    void aSetNamedIsUsed() {
        var n = need(Set.of("TINY"));
        assertEquals(2 * GB, n.bytes());
        assertEquals(List.of("small"), n.sets());
        assertEquals("small (peak measured)", n.why());
    }

    @Test
    void aSetWhoseLargestFileIsReferencedIsUsed() {
        assertEquals(20 * GB, need(Set.of(), new File("org/big", "big.gguf")).bytes());
        // the shared VAE alone is no set's: its size, times the estimate's factor
        var vae = need(Set.of(), new File("org/shared", "vae.safetensors"));
        assertEquals(List.of(), vae.sets());
        assertEquals(Math.round(GB * Catalogue.ESTIMATE_FACTOR), vae.bytes());
    }

    @Test
    void theMostOfItsSetsOrOfOneRepoIsWhatItNeeds() {
        // two sets loaded one after another need the larger, not both
        assertEquals(20 * GB, need(Set.of("small", "big")).bytes());
        // files outside the catalogue: the most of any one repo's, from the cache's sizes
        var n = need(Set.of("small"), new File("org/cached", "a.gguf"), new File("org/cached", "b.gguf"));
        assertEquals(Math.round(10 * GB * Catalogue.ESTIMATE_FACTOR), n.bytes());
        assertTrue(n.why().contains("org/cached"), n.why());
    }

    @Test
    void filesOfUnknownSizeMakeANeedUnknownOrAtLeast() {
        var unknown = need(Set.of(), new File("org/nowhere", "x.gguf"));
        assertFalse(unknown.known());
        assertTrue(unknown.why().contains("org/nowhere:x.gguf"), unknown.why());
        var atLeast = need(Set.of("small"), new File("org/nowhere", "x.gguf"));
        assertTrue(atLeast.known() && atLeast.atLeast());
        assertEquals(2 * GB, atLeast.bytes());
        assertFalse(need(Set.of("nothing", "at all")).known());
    }

    @Test
    void theDownloadsAreEverySetsFilesAndTheRest() {
        var n = need(Set.of("small"), new File("org/cached", "a.gguf"));
        assertEquals(Map.of(new File("org/small", "small.gguf"), "r1", new File("org/cached", "a.gguf"), "-"),
                Map.copyOf(CATALOGUE.downloads(n).entrySet().stream().collect(java.util.stream.Collectors.toMap(
                        Map.Entry::getKey, e -> e.getValue() == null ? "-" : e.getValue()))));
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
            assertEquals(Math.round(download * Catalogue.ESTIMATE_FACTOR), ((Number) Json.get(m, "memory", "bytes")).longValue(),
                    String.valueOf(Json.get(m, "id")));
        }
        assertTrue(estimates > 0);
        // and the real catalogue reads: the 20B chat model needs what was measured
        var real = Catalogue.read(catalog, (r, p) -> OptionalLong.empty());
        assertTrue(real.need(Set.of("gpt-oss-20b"), Set.of()).why().startsWith("gpt-oss-20b (peak measured"));
    }
}
