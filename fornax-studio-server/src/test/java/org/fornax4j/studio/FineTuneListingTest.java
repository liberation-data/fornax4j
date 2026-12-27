package org.fornax4j.studio;

import org.fornax4j.hub.FineTunes;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.TestAccountHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A fine-tune a pull has kept, in Studio (#980): listed in Models by its short name as its base's preset with its own
 * parts, and named by Studio's own pull as the CLI's pull names it. Manifests are written as a pull writes them.
 */
class FineTuneListingTest {
    static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    static final String REF = "ltx-2.5-distilled+acme/ink-tune:q8_0";

    @TempDir Path root;

    /** The file a pull keeps {@link #REF}'s manifest in, as {@code FineTunes.manifest} names it: the reference made safe, and a hash. */
    static String manifestFile() throws Exception { return manifestFile(REF); }

    /** The file a pull keeps {@code ref}'s manifest in. */
    static String manifestFile(String ref) throws Exception {
        byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(ref.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return ref.replace("/", "--").replaceAll("[^A-Za-z0-9._+@-]", "_") + "." + java.util.HexFormat.of().formatHex(h, 0, 4) + ".json";
    }

    /** A kept fine-tune of LTX-2.5 distilled: its own diffusion model, the rest the base's. */
    private Path keep(Path sets, String name) throws Exception {
        return keep(sets, REF, "ltx-2.5-distilled", "q8_0", "ink-tune-Q8_0.gguf", name);
    }

    /** A kept fine-tune {@code ref} of {@code base}: its own diffusion model, {@code file} of acme/ink-tune, the rest the base's. */
    private Path keep(Path sets, String ref, String base, String variant, String file, String name) throws Exception {
        Files.createDirectories(sets);
        Path manifest = sets.resolve(manifestFile(ref));
        Files.writeString(manifest, """
                {
                  "reference": "%s",%s
                  "base": "%s",
                  "repo": "acme/ink-tune",
                  "revision": null,
                  "commit": "%s",
                  "variant": %s,
                  "kept": [],
                  "parts": {
                    "diffusion_model": {"repo": "acme/ink-tune", "path": "%s", "revision": "%s", "sha256": null}
                  }
                }
                """.formatted(ref, name == null ? "" : "\n  \"name\": \"" + name + "\",", base, COMMIT,
                variant == null ? "null" : "\"" + variant + "\"", file, COMMIT));
        return manifest;
    }

    @Test void aKeptFineTuneIsListedByItsShortNameAsItsBasesPresetWithItsOwnDiffusionModel() throws Exception {
        keep(root.resolve("sets"), "ink-tune");
        var catalog = new Catalog(root.resolve("hub"), List.of(), new FineTunes(root.resolve("sets")));
        var models = catalog.models();
        var base = models.stream().filter(m -> m.id().equals("video:ltx-2.5-distilled")).findFirst().orElseThrow();
        var tune = models.stream().filter(m -> m.id().equals("video:" + REF)).findFirst().orElseThrow();
        assertEquals("ink-tune", tune.name());
        assertEquals(Catalog.Kind.video, tune.kind());
        assertEquals(base.engine(), tune.engine());
        assertEquals(base.defaults(), tune.defaults(), "the base preset's defaults");
        var diffusion = tune.parts().stream().filter(p -> p.role().equals("diffusion_model")).findFirst().orElseThrow();
        assertEquals("acme/ink-tune", diffusion.repo());
        assertEquals("ink-tune-Q8_0.gguf", diffusion.file());
        assertEquals(base.parts().stream().filter(p -> p.role().equals("vae")).findFirst().orElseThrow(),
                tune.parts().stream().filter(p -> p.role().equals("vae")).findFirst().orElseThrow(), "a part it hasn't is the base's");
        assertEquals(tune, catalog.find("video:" + REF).orElseThrow(), "found by the id it is listed by");
    }

    /** What Studio lists with the shared server (#1395): a video fine-tune kept here is among its video models. */
    @Test void aKeptVideoFineTuneIsAmongThisComputersVideoModels() throws Exception {
        keep(root.resolve("sets"), "ink-tune");
        var catalog = new Catalog(root.resolve("hub"), List.of(), new FineTunes(root.resolve("sets")));
        try (var studio = new Studio(catalog, 1L << 30, null, java.util.EnumSet.allOf(Catalog.Kind.class), root.resolve("outputs"))) {
            assertEquals(List.of("video:ltx-2.5-distilled", "video:ltx-2.5-dev", "video:" + REF),
                    studio.videoModels().stream().map(m -> ((java.util.Map<?, ?>) m).get("id")).toList());
        }
    }

    @Test void itsOwnPartIsTheFileOfTheCommitItsPullPinnedNotRefsMains() throws Exception {
        keep(root.resolve("sets"), "ink-tune");
        Path cache = root.resolve("hub");
        String newer = "fedcba9876543210fedcba9876543210fedcba98";
        Path repo = cache.resolve("models--acme--ink-tune");
        Path pinned = Files.createDirectories(repo.resolve("snapshots").resolve(COMMIT)).resolve("ink-tune-Q8_0.gguf");
        Files.write(pinned, new byte[] {1});
        Files.write(Files.createDirectories(repo.resolve("snapshots").resolve(newer)).resolve("ink-tune-Q8_0.gguf"), new byte[] {2, 2});
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs").resolve("main"), newer);
        var tune = new Catalog(cache, List.of(), new FineTunes(root.resolve("sets"))).find("video:" + REF).orElseThrow();
        assertEquals(pinned, tune.path("diffusion_model"), "the file its manifest pins, as the hub's pull and status have it");
    }

    @Test void aPartItTakesFromItsBaseIsFoundWhereTheBasesPresetFindsIt() throws Exception {
        // Qwen-Image's text encoder is in either of two repos (anyPart): here only in the second
        String ref = "qwen-image+acme/ink-tune";
        keep(root.resolve("sets"), ref, "qwen-image", null, "qi-tune.safetensors", "qi-tune");
        Path cache = root.resolve("hub");
        ModelFiles.put(cache, "Comfy-Org/HunyuanVideo_1.5_repackaged", "split_files/text_encoders/qwen_2.5_vl_7b_fp8_scaled.safetensors",
                new byte[] {1});
        var models = new Catalog(cache, List.of(), new FineTunes(root.resolve("sets"))).models();
        var base = models.stream().filter(m -> m.id().equals("image:qwen-image-2512")).findFirst().orElseThrow();
        var tune = models.stream().filter(m -> m.id().equals("image:" + ref)).findFirst().orElseThrow();
        assertEquals("qi-tune", tune.name());
        assertEquals("Comfy-Org/HunyuanVideo_1.5_repackaged", base.parts().stream().filter(p -> p.role().equals("llm")).findFirst().orElseThrow().repo());
        assertEquals(base.path("llm"), tune.path("llm"), "the base preset's text encoder, wherever it found it");
        assertEquals("acme/ink-tune", tune.parts().stream().filter(p -> p.role().equals("diffusion_model")).findFirst().orElseThrow().repo());
    }

    @Test void itsOwnPartIsFoundInAModelFolderAndOneFoundNowhereLeavesItListedButNotAvailable() throws Exception {
        keep(root.resolve("sets"), "ink-tune");
        Path folder = root.resolve("models");
        var gone = new Catalog(root.resolve("hub"), List.of(folder), new FineTunes(root.resolve("sets"))).find("video:" + REF).orElseThrow();
        assertNull(gone.path("diffusion_model"), "its repo isn't in the cache, nor in a folder");
        assertFalse(gone.available());
        Path file = Files.write(Files.createDirectories(folder.resolve("acme/ink-tune")).resolve("ink-tune-Q8_0.gguf"), new byte[] {1});
        var found = new Catalog(root.resolve("hub"), List.of(folder), new FineTunes(root.resolve("sets"))).find("video:" + REF).orElseThrow();
        assertEquals(file, found.path("diffusion_model"), "in a folder named for its repo, as a preset's part is found");
    }

    @Test void oneThatKeepsItsBasesDiffusionModelIsListedAsThatPresetWithItsOwnOtherParts() throws Exception {
        String ref = "ltx-2.5-distilled+acme/ink-vae";
        Path sets = Files.createDirectories(root.resolve("sets"));
        Files.writeString(sets.resolve(manifestFile(ref)), """
                {"reference": "%s", "name": "ink-vae", "base": "ltx-2.5-distilled", "repo": "acme/ink-vae", "revision": null,
                 "commit": "%s", "variant": null, "kept": ["diffusion_model"],
                 "parts": {"vae": {"repo": "acme/ink-vae", "path": "vae.safetensors", "revision": "%s", "sha256": null}}}
                """.formatted(ref, COMMIT, COMMIT));
        var models = new Catalog(root.resolve("hub"), List.of(), new FineTunes(sets)).models();
        var base = models.stream().filter(m -> m.id().equals("video:ltx-2.5-distilled")).findFirst().orElseThrow();
        var tune = models.stream().filter(m -> m.id().equals("video:" + ref)).findFirst().orElseThrow();
        assertEquals(base.parts().getFirst(), tune.parts().getFirst(), "the base's own diffusion model, which it kept");
        assertEquals("acme/ink-vae", tune.parts().stream().filter(p -> p.role().equals("vae")).findFirst().orElseThrow().repo());
    }

    @Test void itCarriesTheFineTunesLicenceAndIsntListedWithoutItsBasesPreset() throws Exception {
        keep(root.resolve("sets"), "ink-tune");
        var catalog = new Catalog(root.resolve("hub"), List.of(), new FineTunes(root.resolve("sets")));
        assertTrue(catalog.find("video:" + REF).orElseThrow().license().contains("acme/ink-tune"), "the fine-tune's own licence");
        assertTrue(catalog.fineTunePresets(catalog.imagePresets()).isEmpty(), "no image preset runs LTX-2.5");
    }

    @Test void oneWithNoShortNameIsListedByItsReference() throws Exception {
        keep(root.resolve("sets"), null);
        var tune = new Catalog(root.resolve("hub"), List.of(), new FineTunes(root.resolve("sets"))).find("video:" + REF).orElseThrow();
        assertEquals(REF, tune.name());
    }

    @Test void noneAreListedWithoutAFolderOfThemOrWithAnEmptyOne() throws Exception {
        assertTrue(new Catalog(root.resolve("hub")).models().stream().noneMatch(m -> m.id().contains("+")));
        var none = new Catalog(root.resolve("hub"), List.of(), new FineTunes(root.resolve("absent"))).models();
        assertTrue(none.stream().noneMatch(m -> m.id().contains("+")));
    }

    @Test void aDamagedManifestIsPassedOver() throws Exception {
        keep(root.resolve("sets"), "ink-tune");
        Files.writeString(root.resolve("sets").resolve("broken.json"), "{\"base\": [[[");
        var models = new Catalog(root.resolve("hub"), List.of(), new FineTunes(root.resolve("sets"))).models();
        assertEquals(1, models.stream().filter(m -> m.id().contains("+")).count());
    }

    @Test void studiosPullNamesAFineTuneFromItsRepoAndACatalogueSetNotAtAll() throws Exception {
        Path manifest = keep(TestAccountHome.sets(), null);   // where every app keeps them (#1261): the tests' stand-in's
        try {
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hub")).offline(true).build();
            var tune = hub.named(REF).orElseThrow();
            assertEquals("ink-tune", Pulls.named(tune, hub));
            assertTrue(Files.readString(manifest).contains("\"name\": \"ink-tune\""), "kept in its manifest");
            assertEquals("ink-tune", Pulls.named(tune, hub), "named again, the same name");
            assertNull(Pulls.named(ModelCatalog.require("ltx-2.5-distilled"), hub));
        } finally {
            TestAccountHome.clearSets();
        }
    }

    @Test void aHomeThatCantBeWrittenLeavesItsReferenceToNameIt() throws Exception {
        Path sets = TestAccountHome.sets();
        keep(sets, null);
        try {
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hub")).offline(true).build();
            var tune = hub.named(REF).orElseThrow();
            assertTrue(sets.toFile().setWritable(false));
            try {
                assertNull(Pulls.named(tune, hub));
            } finally {
                assertTrue(sets.toFile().setWritable(true));
            }
            assertFalse(Files.readString(sets.resolve(manifestFile())).contains("\"name\""));
        } finally {
            TestAccountHome.clearSets();
        }
    }
}
