package org.liberationdata.fornax.onnx.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.NativeLibrary;
import org.liberationdata.fornax.api.Detections;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.onnx.OrtSession;

/**
 * Grounding DINO tiny through fornax-api's {@link org.liberationdata.fornax.api.Detector}, in-process: the
 * {@link SyntheticScene} sent as a PNG, as an app sends a photo, finds the pool and the roof where they were drawn, with
 * the same detections as {@link GroundingDino} run directly, so the provider adds nothing and drops nothing. Needs ONNX
 * Runtime and the model at its pinned commit in the Hugging Face cache; skips without them.
 */
class DetectorIT {

    @Test
    void findsThePoolAndTheRoofThroughTheApi() throws Exception {
        assumeTrue(NativeLibrary.locate("onnxruntime").isPresent(), "no ONNX Runtime: -Pfornax.onnx.library");
        var weights = VisionWeights.GROUNDING_DINO_TINY;
        assumeTrue(weights.downloaded(), weights.id() + " not downloaded: " + weights.downloadCommand());
        var png = new ByteArrayOutputStream();
        ImageIO.write(SyntheticScene.image(), "png", png);
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            Detections found = fornax.detector(weights.id()).detect(png.toByteArray(), VisionIT.LABELS);
            found.detections().forEach(d -> System.out.println("found " + d));
            assertEquals(SyntheticScene.SIDE, found.width());
            assertEquals(SyntheticScene.SIDE, found.height());
            assertTrue(found.detections().stream().anyMatch(d -> d.label().equals("swimming pool")
                    && box(d).iou(SyntheticScene.POOL) >= 0.6), "no pool box where the pool was drawn");
            var roof = found.detections().stream().filter(d -> d.label().equals("roof")).findFirst().orElseThrow();
            assertTrue(box(roof).iou(SyntheticScene.ROOF) >= 0.5, "the roof's box is off: " + roof);
            try (var dino = GroundingDino.open(weights, OrtSession.Options.defaults())) {
                List<Detection> direct = dino.detect(SyntheticScene.draw(), VisionIT.LABELS, GroundingDino.Options.defaults());
                assertEquals(direct.stream().map(d -> new Detections.Detection(d.label(), d.score(), d.box().x0(), d.box().y0(),
                        d.box().x1(), d.box().y1())).toList(), found.detections(), "not the model's own detections");
            }
        }
    }

    private static Box box(Detections.Detection d) {
        return new Box(d.x0(), d.y0(), d.x1(), d.y1());
    }
}
