package org.liberationdata.fornax.onnx.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;

/** The vision models' catalogue entries: what kind each is, the parts its adapter opens, and every file pinned. */
class VisionWeightsTest {

    @Test
    void eachIsAPinnedCatalogueSetWithTheParts() {
        assertEquals(ModelSet.Kind.DETECTION, VisionWeights.GROUNDING_DINO_TINY.set().kind());
        assertEquals(ModelSet.Kind.SEGMENTATION, VisionWeights.SAM2_1_TINY.set().kind());
        assertEquals(ModelSet.Kind.SEGMENTATION, VisionWeights.SAM2_1_SMALL.set().kind());
        assertEquals(ModelSet.Kind.DETECTION, VisionWeights.FLORENCE_2_BASE.set().kind());
        assertEquals(List.of("model", "tokenizer"), roles(VisionWeights.GROUNDING_DINO_TINY));
        assertEquals(List.of("vision", "embed", "encoder", "decoder", "tokenizer", "preprocessor", "generation"),
                roles(VisionWeights.FLORENCE_2_BASE));
        for (var w : List.of(VisionWeights.SAM2_1_TINY, VisionWeights.SAM2_1_SMALL)) {
            assertEquals(List.of("encoder", "encoder data", "decoder", "decoder data"), roles(w));
        }
        for (var w : VisionWeights.values()) {
            assertEquals(w == VisionWeights.FLORENCE_2_BASE ? ModelCatalog.FLORENCE_2_LICENSE : ModelCatalog.ONNX_COMMUNITY_LICENSE,
                    w.license());
            assertEquals("onnxruntime", w.set().engine());
            w.set().parts().forEach(p -> assertTrue(p.primary().pinned(), w + " " + p.role() + " isn't pinned"));
        }
    }

    static List<String> roles(VisionWeights w) {
        return w.set().parts().stream().map(ModelSet.Part::role).toList();
    }

    @Test
    void namedByIdOrName() {
        assertEquals(VisionWeights.SAM2_1_SMALL, VisionWeights.named("sam2.1-small"));
        assertEquals(VisionWeights.SAM2_1_SMALL, VisionWeights.named("SAM2_1_SMALL"));
        assertEquals(VisionWeights.GROUNDING_DINO_TINY, VisionWeights.named("grounding-dino-tiny"));
        assertEquals("Grounding DINO tiny", VisionWeights.GROUNDING_DINO_TINY.title());
        assertEquals("object detector", VisionWeights.GROUNDING_DINO_TINY.kind());
        assertEquals("segmentation model", VisionWeights.SAM2_1_TINY.kind());
        assertEquals("segmentation model", VisionWeights.SAM2_1_SMALL.kind());
        assertEquals(VisionWeights.FLORENCE_2_BASE, VisionWeights.named("florence-2-base"));
        assertEquals("Florence-2 base", VisionWeights.FLORENCE_2_BASE.title());
        assertEquals("object detector", VisionWeights.FLORENCE_2_BASE.kind());
        assertThrows(IllegalArgumentException.class, () -> VisionWeights.named("owlv2"));
    }

    /** One command fetches every file of the set, at the commit the catalogue pins: a pull of the set by its id. */
    @Test
    void theDownloadCommandPullsTheWholeSet() {
        assertEquals("fornax pull sam2.1-tiny", VisionWeights.SAM2_1_TINY.downloadCommand());
        assertEquals("fornax pull sam2.1-small", VisionWeights.SAM2_1_SMALL.downloadCommand());
        assertEquals("fornax pull grounding-dino-tiny", VisionWeights.GROUNDING_DINO_TINY.downloadCommand());
        assertEquals("fornax pull florence-2-base", VisionWeights.FLORENCE_2_BASE.downloadCommand());
    }

    /** A part with a {@code "<role> data"} part opens with it as its sibling; one without, alone. Needs the files. */
    @Test
    void aSourceCarriesItsDataFileOnlyWhenTheSetHasOne() {
        assumeTrue(VisionWeights.SAM2_1_TINY.downloaded() && VisionWeights.GROUNDING_DINO_TINY.downloaded(), "not downloaded");
        var encoder = VisionWeights.SAM2_1_TINY.source("encoder");
        assertEquals("vision_encoder.onnx", encoder.model().path().getFileName().toString());
        assertEquals(List.of("vision_encoder.onnx_data"),
                encoder.siblings().stream().map(s -> s.path().getFileName().toString()).toList());
        assertEquals(List.of(), VisionWeights.GROUNDING_DINO_TINY.source("model").siblings());
    }

    @Test
    void aPartTheSetDoesntHaveIsRefused() {
        var e = assertThrows(IllegalArgumentException.class, () -> VisionWeights.SAM2_1_TINY.pinned("tokenizer"));
        assertEquals("sam2.1-tiny has no tokenizer", e.getMessage());
    }
}
