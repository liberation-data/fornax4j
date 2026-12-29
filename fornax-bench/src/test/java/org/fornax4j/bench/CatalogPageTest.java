package org.fornax4j.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.fornax4j.bench.Benchmarks.JSON;

/** catalog.json and the docs' catalogue lists: what they hold, and that the repository's copies are current. */
class CatalogPageTest {
    @TempDir Path dir;

    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";

    private static ModelSet chat(String id) {
        return ModelSet.of(id, Kind.CHAT, id.toUpperCase(), "llama.cpp", Part.of("gguf", "org/" + id, id + ".gguf"));
    }

    /** A hub that knows every file named, at 1 GB each, under apache-2.0, and counts what it was asked to fetch. */
    private static CatalogPage.Hub hub(List<String> fetched) { return new CatalogPage.Hub(Map.of(), fetcher(fetched)); }

    private static Function<String, CatalogPage.RepoFacts> fetcher(List<String> fetched) {
        return key -> {
            fetched.add(key);
            String repo = key.substring(0, key.indexOf('@'));
            String id = repo.substring(repo.indexOf('/') + 1);
            return new CatalogPage.RepoFacts("apache-2.0", Map.of(id + ".gguf", 1_000_000_000L, "mmproj.gguf", 500_000_000L));
        };
    }

    @Test
    void aModelHasItsFieldsAndItsCapabilitiesInTheWireSpelling() {
        ModelSet m = chat("qwen3-4b").withCapabilities(Capability.GENERIC_TOOLS, Capability.CHAT, Capability.TOOLS, Capability.OCR)
                .withAliases("chat:qwen3-4b").withGated(true).withLicense("a note");
        JsonNode n = CatalogPage.build(List.of(m), hub(new ArrayList<>()), null).path("models").get(0);
        assertEquals("qwen3-4b", n.path("id").asText());
        assertEquals("chat:qwen3-4b", n.path("aliases").get(0).asText());
        assertEquals("chat", n.path("kind").asText());
        assertEquals("llama.cpp", n.path("engine").path("id").asText());
        assertEquals("llama.cpp", n.path("engine").path("name").asText());
        assertEquals("fornax-llama", n.path("engine").path("module").asText());
        // Capability's order, lower case, as GET /v1/models spells them
        assertEquals(List.of("chat", "tools", "generic_tools", "ocr"), strings(n.path("capabilities")));
        assertEquals(List.of("chat", "tools", "vision"), strings(n.path("segments")));
        assertTrue(n.path("gated").asBoolean());
        assertEquals("apache-2.0", n.path("license").path("name").asText());
        assertEquals("a note", n.path("license").path("note").asText());
        assertEquals("org/qwen3-4b", n.path("hf").path("repo").asText());
        assertEquals("main", n.path("hf").path("revision").asText());
        assertEquals(1_000_000_000L, n.path("files").get(0).path("bytes").asLong());
        assertEquals(1_000_000_000L, n.path("downloadBytes").asLong());
        assertEquals("estimate", n.path("memory").path("basis").asText());
        assertEquals(1_200_000_000L, n.path("memory").path("bytes").asLong());
        assertTrue(n.path("featured").asBoolean(), "qwen3-4b is featured");
        assertEquals("A small, capable chat model that calls tools; a good first model.", n.path("line").asText());
    }

    @Test
    void aModelThatDeclaresNoCapabilitiesHasNoneAndIsListedByItsKind() {
        ModelSet m = ModelSet.of("seer", Kind.VISION, "Seer", "llama.cpp", Part.of("gguf", "org/seer", "seer.gguf"),
                Part.of("mmproj", "org/seer", "mmproj.gguf"));
        JsonNode n = CatalogPage.build(List.of(m), hub(new ArrayList<>()), null).path("models").get(0);
        assertEquals(0, n.path("capabilities").size());
        assertEquals(List.of("vision"), strings(n.path("segments")));
        assertEquals(1_500_000_000L, n.path("downloadBytes").asLong());
        assertFalse(n.path("featured").asBoolean());
        assertEquals("A vision-language model, on llama.cpp.", n.path("line").asText(), "no line of its own: its kind and engine");
    }

    @Test
    void anEngineNamesItsModuleAndAnUnknownOneFails() {
        Part gguf = Part.of("gguf", "org/x", "x.gguf");
        assertEquals(new CatalogPage.Engine("llama.cpp", "llama.cpp", "fornax-tts"),
                CatalogPage.engine(ModelSet.of("talker", Kind.SPEECH, "Talker", "llama.cpp", gguf)), "speech has its own llama.cpp");
        assertEquals(new CatalogPage.Engine("onnxruntime", "ONNX Runtime", "fornax-onnx"),
                CatalogPage.engine(ModelSet.of("finder", Kind.DETECTION, "Finder", "onnxruntime", gguf)));
        var e = assertThrows(IllegalStateException.class,
                () -> CatalogPage.engine(ModelSet.of("odd", Kind.CHAT, "Odd", "odd.cpp", gguf)));
        assertTrue(e.getMessage().contains("odd.cpp") && e.getMessage().contains("engines.ts"), e.getMessage());
        // every catalogue model has one, and catalog.json says which version of the file this is
        ModelCatalog.all().forEach(CatalogPage::engine);
        assertEquals(2, CatalogPage.build(List.of(chat("a")), hub(new ArrayList<>()), null).path("schemaVersion").asInt());
    }

    @Test
    void segmentsCountTheirModelsAndFeaturedKeepsOnlyCatalogueIds() {
        JsonNode c = CatalogPage.build(List.of(chat("qwen3-4b"), chat("other")), hub(new ArrayList<>()), null);
        assertEquals(List.of("chat", "tools", "vision", "image", "video", "audio", "embeddings"),
                c.path("segments").findValuesAsText("id"));
        assertEquals(2, c.path("segments").get(0).path("count").asInt());
        assertEquals(0, c.path("segments").get(1).path("count").asInt(), "nothing declares tools");
        assertEquals(List.of("qwen3-4b"), strings(c.path("featured")));
    }

    @Test
    void measuredMemoryIsTheLargestPeakAndNamesWhere() throws Exception {
        JsonNode measured = JSON.readTree("""
                {"profiles": {"box": {"name": "A Box"}},
                 "models": {"qwen3-4b": {"results": {"box": {
                     "vulkan": {"peakRssGiB": 1.0, "peakGpuGiB": 2.0},
                     "hip": {"peakRssGiB": 1.5, "peakGpuGiB": null}}}}}}""");
        JsonNode mem = CatalogPage.build(List.of(chat("qwen3-4b")), hub(new ArrayList<>()), measured).path("models").get(0).path("memory");
        assertEquals("measured", mem.path("basis").asText());
        assertEquals(3L << 30, mem.path("bytes").asLong());
        assertEquals("peak measured, A Box, Vulkan", mem.path("note").asText());
        // a profile the file doesn't name is named by its key
        JsonNode unnamed = JSON.readTree("""
                {"models": {"qwen3-4b": {"results": {"box": {"metal": {"peakRssGiB": 2.0}}}}}}""");
        assertEquals("peak measured, box, Metal", CatalogPage.memory("qwen3-4b", 1, unnamed).path("note").asText());
    }

    @Test
    void theHubIsAskedOnlyForWhatCatalogJsonLacks() {
        List<String> fetched = new ArrayList<>();
        ObjectNode first = CatalogPage.build(List.of(chat("a")), hub(fetched), null);
        assertEquals(List.of("org/a@main"), fetched);
        var known = CatalogPage.knownFacts(first);
        CatalogPage.Hub again = new CatalogPage.Hub(known, fetcher(fetched));
        CatalogPage.build(List.of(chat("a"), chat("b")), again, null);
        assertEquals(List.of("org/a@main", "org/b@main"), fetched, "a is known; only b is asked for");
        // offline, a file catalog.json doesn't have fails, saying what to run
        var offline = new CatalogPage.Hub(known, null);
        var e = assertThrows(IllegalStateException.class, () -> CatalogPage.build(List.of(chat("b")), offline, null));
        assertTrue(e.getMessage().contains("syncCatalog"), e.getMessage());
    }

    @Test
    void aRepoKnownWithoutTheFileIsAskedAgain() {
        List<String> fetched = new ArrayList<>();
        var known = Map.of("org/a@main", new CatalogPage.RepoFacts("mit", Map.of("old.gguf", 1L)));
        long size = new CatalogPage.Hub(known, fetcher(fetched)).size(chat("a").parts().getFirst().primary());
        assertEquals(1_000_000_000L, size);
        assertEquals(List.of("org/a@main"), fetched);
    }

    @Test
    void aFileTheHubDoesntListFails() {
        var hub = new CatalogPage.Hub(Map.of(), key -> new CatalogPage.RepoFacts("mit", Map.of("other.gguf", 1L)));
        var e = assertThrows(IllegalStateException.class, () -> hub.size(chat("a").parts().getFirst().primary()));
        assertTrue(e.getMessage().contains("has no a.gguf"), e.getMessage());
    }

    @Test
    void aRepoWhoseCardStatesNoLicenseTakesTheOriginalsWhereKnown() {
        var known = Map.of("ggml-org/GLM-OCR-GGUF@main", new CatalogPage.RepoFacts(null, Map.of("g.gguf", 1L)),
                "org/x@main", new CatalogPage.RepoFacts(null, Map.of("x.gguf", 1L)));
        var hub = new CatalogPage.Hub(known, null);
        assertEquals("mit", hub.license(new ModelSet.Source("ggml-org/GLM-OCR-GGUF", "g.gguf")));
        assertNull(hub.license(new ModelSet.Source("org/x", "x.gguf")), "none known: the page says it isn't stated");
    }

    @Test
    void theMainPartIsTheWeightsNotWhatIsListedFirst() {
        ModelSet song = ModelSet.of("s", Kind.SONG, "S", "acestep.cpp", Part.of("lm", "org/lm", "lm.gguf"),
                Part.of("dit", "org/dit", "dit.gguf"));
        assertEquals("dit", CatalogPage.mainPart(song).role());
        ModelSet odd = ModelSet.of("o", Kind.SONG, "O", "x", Part.of("vae", "org/v", "v.gguf"), Part.of("lm", "org/l", "l.gguf"));
        assertEquals("vae", CatalogPage.mainPart(odd).role(), "no weights role: the first part");
    }

    @Test
    void detectorsAndVadAreListedUnderATrait() {
        for (ModelSet m : ModelCatalog.all())
            assertTrue(CatalogPage.SEGMENTS.stream().anyMatch(s -> s.has(m)), m.id() + " is under no trait");
        ModelSet dino = ModelCatalog.require("grounding-dino-tiny");
        assertTrue(CatalogPage.SEGMENTS.stream().filter(s -> s.has(dino)).anyMatch(s -> s.id().equals("vision")));
    }

    @Test
    void theHubsListingGivesSizesAndTheCardsLicense() throws Exception {
        var f = CatalogPage.parseHubListing(JSON.readTree("""
                {"cardData": {"license": "other", "license_name": "some-license"},
                 "siblings": [{"rfilename": "w.gguf", "size": 42}, {"rfilename": "README.md"}]}"""));
        assertEquals("some-license", f.license());
        assertEquals(Map.of("w.gguf", 42L), f.sizes());
        assertNull(CatalogPage.parseHubListing(JSON.readTree("{\"siblings\": []}")).license());
    }

    @Test
    void featuredIdsAreAllInTheCatalogueAndFillEveryShownSegment() {
        for (String id : CatalogPage.FEATURED) assertTrue(ModelCatalog.byName(id).isPresent(), id + " isn't in the catalogue");
        for (var s : CatalogPage.SEGMENTS) {
            long models = ModelCatalog.all().stream().filter(s::has).count();
            long featured = ModelCatalog.all().stream().filter(s::has).filter(m -> CatalogPage.FEATURED.contains(m.id())).count();
            if (models > 0) assertTrue(featured >= Math.min(models, 2), s.id() + " shows " + featured + " featured models");
        }
        for (String id : CatalogPage.LINES.keySet()) assertTrue(ModelCatalog.byName(id).isPresent(), "a line for " + id + ", which isn't in the catalogue");
    }

    // ---- the docs' lists ----

    @Test
    void blocksAreWrittenBetweenTheirMarkersAndTheRestIsKept() {
        List<ModelSet> sets = List.of(chat("a"), chat("b"), chat("c"));
        JsonNode catalog = CatalogPage.build(sets, hub(new ArrayList<>()), null);
        String doc = "before\n<!-- catalogue:aliases -->\nstale text\n<!-- /catalogue:aliases -->\nafter\n";
        String out = AliasLists.render(doc, List.of("aliases"), sets, catalog);
        assertTrue(out.startsWith("before\n<!-- catalogue:aliases -->\n\nThe aliases are"), out);
        assertTrue(out.contains("`a`, `b` and `c`.\n\n<!-- /catalogue:aliases -->\nafter\n"), out);
        assertFalse(out.contains("stale text"));
        assertEquals(out, AliasLists.render(out, List.of("aliases"), sets, catalog), "rendering is stable");
        for (String line : out.split("\n")) assertTrue(line.length() <= 120, line);
    }

    @Test
    void theKindsTableGroupsByEngineAndNotesSizeAndGating() {
        List<ModelSet> sets = List.of(chat("a"),
                ModelSet.of("w", Kind.TRANSCRIPTION, "W", "whisper.cpp", Part.of("model", "org/w", "w.bin")),
                ModelSet.of("q", Kind.TRANSCRIPTION, "Q", "llama.cpp", Part.of("gguf", "org/q", "q.gguf")),
                ModelSet.of("v", Kind.VIDEO, "V", "sd", Part.of("diffusion_model", "org/v", "v.gguf")).withGated(true));
        String t = AliasLists.kinds(sets, Map.of("v", 40_000_000_000L));
        assertTrue(t.contains("| `CHAT` | `a` |"), t);
        assertTrue(t.contains("| `TRANSCRIPTION` | whisper.cpp: `w`; llama.cpp: `q` |"), t);
        assertTrue(t.contains("| `VIDEO` | `v` (about 40 GB, gated) |"), t);
        assertFalse(t.contains("IMAGE"), "a kind with no sets has no row");
    }

    @Test
    void anUnknownOrUnclosedBlockFails() {
        JsonNode catalog = CatalogPage.build(List.of(chat("a")), hub(new ArrayList<>()), null);
        assertThrows(IllegalArgumentException.class, () -> AliasLists.render("<!-- catalogue:nope -->\n<!-- /catalogue:nope -->", List.of(), List.of(chat("a")), catalog));
        assertThrows(IllegalArgumentException.class, () -> AliasLists.render("<!-- catalogue:aliases -->\n", List.of(), List.of(chat("a")), catalog));
        assertThrows(IllegalArgumentException.class, () -> AliasLists.render("<!-- catalogue:aliases", List.of(), List.of(chat("a")), catalog));
    }

    @Test
    void aDocWithCrlfLineEndsKeepsThem() {
        List<ModelSet> sets = List.of(chat("a"));
        JsonNode catalog = CatalogPage.build(sets, hub(new ArrayList<>()), null);
        String out = AliasLists.render("one\r\n<!-- catalogue:aliases -->\r\n<!-- /catalogue:aliases -->\r\ntwo\r\n", List.of("aliases"), sets, catalog);
        assertTrue(out.startsWith("one\r\n<!-- catalogue:aliases -->\r\n\r\nThe aliases"), out);
        assertTrue(out.endsWith("<!-- /catalogue:aliases -->\r\ntwo\r\n"), out);
        assertFalse(out.replace("\r\n", "").contains("\n"), "no bare LF");
    }

    @Test
    void aDocWithoutItsBlockFails() {
        JsonNode catalog = CatalogPage.build(List.of(chat("a")), hub(new ArrayList<>()), null);
        var e = assertThrows(IllegalArgumentException.class, () -> AliasLists.render("markers deleted\n", List.of("aliases"), List.of(chat("a")), catalog));
        assertTrue(e.getMessage().contains("catalogue:aliases"), e.getMessage());
    }

    // ---- the repository's copies ----

    @Test
    void theRepositorysCatalogJsonAndListsAreCurrent() throws Exception {
        List<Path> stale = CatalogPage.stale(repo());
        assertTrue(stale.isEmpty(), "stale, from ModelCatalog: " + stale + ". Run ./gradlew syncCatalog");
    }

    /**
     * The website's Tools segment holds exactly the models the catalogue declares {@code TOOLS} for
     * ({@link ModelCatalog#declared}), each listing its capabilities as declared: the declaration a Fornax4j Server's
     * {@code /v1/models}, {@code Fornax.models()} and Studio's routes list too (fornax4j#540), so the picker and Studio
     * can't disagree on which chat models call tools.
     */
    @Test
    void theWebsitesToolsSegmentIsTheCataloguesDeclaration() throws Exception {
        JsonNode catalog = JSON.readTree(repo().resolve(CatalogPage.CATALOG).toFile());
        int tools = 0;
        for (JsonNode n : catalog.path("models")) {
            String id = n.path("id").asText();
            var declared = ModelCatalog.declared(ModelCatalog.require(id));
            assertEquals(declared.stream().sorted().map(c -> c.name().toLowerCase(java.util.Locale.ROOT)).toList(),
                    strings(n.path("capabilities")), id);
            assertEquals(declared.contains(Capability.TOOLS), strings(n.path("segments")).contains("tools"), id);
            if (declared.contains(Capability.TOOLS)) tools++;
        }
        assertTrue(tools > 0, "no model in the Tools segment");
    }

    /** The reranker is on the website's Embeddings segment, with its card line, as the segments say it (#745). */
    @Test
    void theRerankerIsInTheEmbeddingsSegmentWithACardLine() throws Exception {
        JsonNode catalog = JSON.readTree(repo().resolve(CatalogPage.CATALOG).toFile());
        JsonNode reranker = null;
        for (JsonNode n : catalog.path("models")) if (n.path("id").asText().equals("qwen3-reranker-0.6b")) reranker = n;
        assertNotNull(reranker, "in catalog.json");
        assertEquals(List.of("embeddings"), strings(reranker.path("segments")));
        assertEquals(List.of("rerank"), strings(reranker.path("capabilities")));
        assertTrue(reranker.path("line").asText().startsWith("Reranks search results"), reranker.toString());
        assertTrue(CatalogPage.FEATURED.contains("qwen3-reranker-0.6b"));
    }

    @Test
    void aStaleListIsCaught() throws Exception {
        Path root = repo();
        for (Path p : List.of(CatalogPage.CATALOG, CatalogPage.MEASURED, CatalogPage.FIGURES, AliasLists.README,
                AliasLists.MODELS_GUIDE, AliasLists.REFERENCE)) {
            if (!Files.exists(root.resolve(p))) continue;   // measured memory, once there is some
            Files.createDirectories(dir.resolve(p).toAbsolutePath().getParent());
            Files.copy(root.resolve(p), dir.resolve(p));
        }
        assertEquals(List.of(), CatalogPage.stale(dir));
        Path readme = dir.resolve(AliasLists.README);
        Files.writeString(readme, Files.readString(readme).replace("`qwen3-4b`, ", ""));
        assertEquals(List.of(AliasLists.README), CatalogPage.stale(dir));
        // the same text with CRLF line ends, as a Windows checkout has it, is current
        Files.copy(root.resolve(AliasLists.README), readme, StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(readme, Files.readString(readme).replace("\n", "\r\n"));
        assertEquals(List.of(), CatalogPage.stale(dir));
        // fornax-core's figures, as catalog.json says them (#1408)
        Path figures = dir.resolve(CatalogPage.FIGURES);
        Files.writeString(figures, Files.readString(figures).replace("memory\tqwen3-4b\t", "memory\tqwen3-4b\t1"));
        assertEquals(List.of(CatalogPage.FIGURES), CatalogPage.stale(dir));
    }

    private static Path repo() { return Path.of(System.getProperty("fornax.repo", "..")); }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }
}
