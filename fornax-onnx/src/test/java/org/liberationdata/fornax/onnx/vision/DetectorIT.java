package org.liberationdata.fornax.onnx.vision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.NativeLibrary;
import org.liberationdata.fornax.api.DetectRequest;
import org.liberationdata.fornax.api.Detections;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.onnx.OrtSession;

/**
 * The detection models through fornax-api's {@link org.liberationdata.fornax.api.Detector}, in-process, each giving the
 * same detections as its class run directly, so the provider adds nothing and drops nothing: Grounding DINO tiny, the
 * {@link SyntheticScene} sent as a PNG, as an app sends a photo, finding the pool and the roof where they were drawn; and
 * Florence-2 base, the website's splash photo sent as its JPEG with no labels, its {@code <OD>} boxes unscored. Needs
 * ONNX Runtime and the models at their pinned commits in the Hugging Face cache; skips without them.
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

    @Test
    void florenceFindsWithoutLabelsThroughTheApi() throws Exception {
        assumeTrue(NativeLibrary.locate("onnxruntime").isPresent(), "no ONNX Runtime: -Pfornax.onnx.library");
        var weights = VisionWeights.FLORENCE_2_BASE;
        assumeTrue(weights.downloaded(), weights.id() + " not downloaded: " + weights.downloadCommand());
        byte[] jpeg = Files.readAllBytes(Path.of("..").toAbsolutePath().normalize().resolve("website/src/assets/splash.jpg"));
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            var detector = fornax.detector(weights.id());
            assertThrows(IllegalArgumentException.class, () -> detector.detect(jpeg, List.of("cup")), "labels, refused");
            Detections found = detector.detect(jpeg);
            found.detections().forEach(d -> System.out.println("found " + d));
            assertEquals(1536, found.width());
            assertEquals(1024, found.height());
            assertFalse(found.detections().isEmpty(), "nothing found in the splash photo");
            assertTrue(found.detections().stream().allMatch(d -> d.score() == null), "a score Florence-2 doesn't give");
            try (var florence = Florence2.open(weights, OrtSession.Options.defaults())) {
                var direct = (Florence2.Boxes) florence.run(Rgb.decodeUpright(jpeg, Rgb.Limits.standard()), Florence2.Task.OD).answer();
                assertEquals(direct.boxes().stream().map(l -> new Detections.Detection(l.label(), null, l.box().x0(), l.box().y0(),
                        l.box().x1(), l.box().y1())).toList(), found.detections(), "not the model's own detections");
            }
            assertEquals(found.detections().subList(0, 1), detector.detect(DetectRequest.of(jpeg).withMaxDetections(1)).detections());
        }
    }

    private static Box box(Detections.Detection d) {
        return new Box(d.x0(), d.y0(), d.x1(), d.y1());
    }
}
