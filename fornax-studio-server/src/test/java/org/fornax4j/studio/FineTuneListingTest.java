package org.fornax4j.studio;

import org.fornax4j.hub.FineTunes;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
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
    static String manifestFile() throws Exception {
        byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(REF.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return REF.replace("/", "--").replaceAll("[^A-Za-z0-9._+@-]", "_") + "." + java.util.HexFormat.of().formatHex(h, 0, 4) + ".json";
    }

    /** A kept fine-tune of LTX-2.5 distilled: its own diffusion model, the rest the base's. */
    private Path keep(Path sets, String name) throws Exception {
        Files.createDirectories(sets);
        Path manifest = sets.resolve(manifestFile());
        Files.writeString(manifest, """
                {
                  "reference": "%s",%s
                  "base": "ltx-2.5-distilled",
                  "repo": "acme/ink-tune",
                  "revision": null,
                  "commit": "%s",
                  "variant": "q8_0",
                  "kept": [],
                  "parts": {
                    "diffusion_model": {"repo": "acme/ink-tune", "path": "ink-tune-Q8_0.gguf", "revision": "%s", "sha256": null}
                  }
                }
                """.formatted(REF, name == null ? "" : "\n  \"name\": \"" + name + "\",", COMMIT, COMMIT));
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
        Path home = root.resolve("home");
        Path manifest = keep(home.resolve("sets"), null);
        String was = System.getProperty(org.fornax4j.hub.FornaxHome.PROPERTY);
        System.setProperty(org.fornax4j.hub.FornaxHome.PROPERTY, home.toString());   // ModelCatalog's lookups read it too
        try {
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hub")).home(home).offline(true).build();
            var tune = hub.named(REF).orElseThrow();
            assertEquals("ink-tune", Pulls.named(tune, hub));
            assertTrue(Files.readString(manifest).contains("\"name\": \"ink-tune\""), "kept in its manifest");
            assertEquals("ink-tune", Pulls.named(tune, hub), "named again, the same name");
            assertNull(Pulls.named(ModelCatalog.require("ltx-2.5-distilled"), hub));
        } finally {
            if (was == null) System.clearProperty(org.fornax4j.hub.FornaxHome.PROPERTY);
            else System.setProperty(org.fornax4j.hub.FornaxHome.PROPERTY, was);
        }
    }

    @Test void aHomeThatCantBeWrittenLeavesItsReferenceToNameIt() throws Exception {
        Path home = root.resolve("home");
        keep(home.resolve("sets"), null);
        String was = System.getProperty(org.fornax4j.hub.FornaxHome.PROPERTY);
        System.setProperty(org.fornax4j.hub.FornaxHome.PROPERTY, home.toString());
        try {
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hub")).home(home).offline(true).build();
            var tune = hub.named(REF).orElseThrow();
            assertTrue(home.resolve("sets").toFile().setWritable(false));
            try {
                assertNull(Pulls.named(tune, hub));
            } finally {
                assertTrue(home.resolve("sets").toFile().setWritable(true));
            }
            assertFalse(Files.readString(home.resolve("sets").resolve(manifestFile())).contains("\"name\""));
        } finally {
            if (was == null) System.clearProperty(org.fornax4j.hub.FornaxHome.PROPERTY);
            else System.setProperty(org.fornax4j.hub.FornaxHome.PROPERTY, was);
        }
    }
}
