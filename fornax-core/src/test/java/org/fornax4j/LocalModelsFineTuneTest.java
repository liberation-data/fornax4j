package org.fornax4j;

import org.fornax4j.api.Capability;
import org.fornax4j.hub.FineTuneRef;
import org.fornax4j.hub.FornaxHome;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A fine-tune a pull kept (#890), named as a server and the in-process providers name models: found by its reference,
 * with its own files, and listed beside the catalogue's sets once on disk. Its files are in a model folder and its
 * manifest in a temporary Fornax4j folder; the hub is offline. No network, no GPU.
 */
class LocalModelsFineTuneTest {
    static final String REF = "z-image-turbo+acme/Turbo:q8_0", TUNED = "split/diffusion_models/turbo-Q8_0.gguf";

    @TempDir Path dir;
    String home;

    @BeforeEach
    void keep() throws Exception {
        home = System.getProperty(FornaxHome.PROPERTY);
        System.setProperty(FornaxHome.PROPERTY, dir.resolve("home").toString());
        ModelSet turbo = ModelCatalog.require("z-image-turbo");
        for (var p : turbo.parts()) put(p.primary().file());
        put("acme/Turbo/" + TUNED);   // a model folder's file of the repo, under its name
        String commit = "0123456789abcdef0123456789abcdef01234567";
        ModelSet tuned = new ModelSet(REF, turbo.kind(), "Z-Image Turbo, acme/Turbo Q8_0 (fine-tune)", turbo.engine(),
                List.of(new ModelSet.Part("diffusion_model", List.of(new ModelSet.Source("acme/Turbo", TUNED, commit))),
                        turbo.part("vae").orElseThrow(), turbo.part("llm").orElseThrow()),
                null, false, List.of(), turbo.capabilities(), List.of(),
                new ModelSet.FineTune(turbo.id(), "acme/Turbo", null, commit, "q8_0", List.of()));
        // kept as a pull keeps it: a hub's pull of a set whose files are all on disk writes its manifest
        hub().pull(tuned, PullListener.NONE);
        assertEquals(tuned.parts(), ModelCatalog.byName(REF).orElseThrow().parts());
    }

    @AfterEach
    void restore() {
        if (home == null) System.clearProperty(FornaxHome.PROPERTY); else System.setProperty(FornaxHome.PROPERTY, home);
    }

    private void put(String path) throws Exception {
        Path f = dir.resolve("models").resolve(path);
        Files.createDirectories(f.getParent());
        Files.write(f, new byte[16]);
    }

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).build();
    }

    @Test void aKeptFineTuneIsFoundByItsReferenceAndListedBesideTheCatalogue() {
        var models = new LocalModels(hub(), new ModelPool(1L << 30, null), List.of(), false, Map.of(), Map.of(),
                PullListener.NONE, s -> {}, LocalModels.Wording.IN_PROCESS);
        assertTrue(FineTuneRef.looksLike(REF));
        assertEquals(Capability.IMAGE, models.use(REF));
        assertTrue(models.downloaded(REF, Capability.IMAGE));
        var found = models.find(REF, Capability.IMAGE, true);
        assertEquals(REF, found.id());
        assertEquals(dir.resolve("models/acme/Turbo/" + TUNED), found.file("diffusion_model"));
        assertEquals(8, ModelCatalog.imageSteps(found.set()), "the base's steps");
        assertTrue(models.here(Set.of(Capability.IMAGE)).stream().anyMatch(h -> h.id().equals(REF)));
    }
}
