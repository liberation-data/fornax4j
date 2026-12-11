package org.liberationdata.fornax.snippets;

// --8<-- [start:detect]
import org.liberationdata.fornax.onnx.OrtSession;
import org.liberationdata.fornax.onnx.vision.Detection;
import org.liberationdata.fornax.onnx.vision.GroundingDino;
import org.liberationdata.fornax.onnx.vision.Rgb;
import org.liberationdata.fornax.onnx.vision.VisionWeights;

import java.nio.file.Path;
import java.util.List;
// --8<-- [end:detect]
// --8<-- [start:florence]
import org.liberationdata.fornax.onnx.vision.Florence2;
// --8<-- [end:florence]
// --8<-- [start:segment]
import org.liberationdata.fornax.onnx.vision.Mask;
import org.liberationdata.fornax.onnx.vision.Sam2;
// --8<-- [end:segment]
import org.liberationdata.fornax.onnx.vision.Box;

/** The snippets of website/src/content/docs/docs/guides/detection.md: compiled, never run. */
class DetectionGuide {
    void detect() {
        // --8<-- [start:detect]
        Rgb photo = Rgb.read(Path.of("aerial.jpg"), Rgb.Limits.standard());

        try (var dino = GroundingDino.open(VisionWeights.GROUNDING_DINO_TINY, OrtSession.Options.defaults())) {
            List<Detection> found = dino.detect(photo, List.of("roof", "swimming pool", "solar panel"),
                    GroundingDino.Options.defaults());
            for (Detection d : found) {
                System.out.printf("%s %.2f %s%n", d.label(), d.score(), d.box());   // box in the photo's own pixels
            }
        }
        // --8<-- [end:detect]
    }

    void florence(Rgb photo) {
        // --8<-- [start:florence]
        try (var florence = Florence2.open(VisionWeights.FLORENCE_2_BASE, OrtSession.Options.defaults())) {
            var caption = (Florence2.Text) florence.run(photo, Florence2.Task.CAPTION).answer();
            System.out.println(caption.text());                  // "A brick oven with a fire inside of it."

            var things = (Florence2.Boxes) florence.run(photo, Florence2.Task.OD).answer();
            for (var t : things.boxes()) {
                System.out.println(t.label() + " " + t.box());   // no score: Florence-2 writes boxes, it doesn't score them
            }

            var text = (Florence2.Lines) florence.run(photo, Florence2.Task.OCR_WITH_REGION).answer();
            for (var line : text.lines()) {
                System.out.println(line.text() + " " + line.quad());   // four corners, in the photo's pixels
            }
        }
        // --8<-- [end:florence]
    }

    void florenceOptions(Florence2 florence, Rgb photo) {
        // --8<-- [start:florence-options]
        var quick = florence.run(photo, Florence2.Task.DETAILED_CAPTION, Florence2.Options.greedy());   // one beam
        var shortOne = florence.run(photo, Florence2.Task.CAPTION, new Florence2.Options(3, 20));       // 3 beams, 20 tokens at most
        // --8<-- [end:florence-options]
    }

    void segment(Rgb photo, List<Detection> found) {
        // --8<-- [start:segment]
        double metresPerPixel = 0.1;                       // the photo's ground size per pixel

        try (var sam = Sam2.open(VisionWeights.SAM2_1_TINY, OrtSession.Options.defaults());
             var encoded = sam.encode(photo)) {            // the image encoder: once per photo
            for (Detection d : found) {
                Mask mask = encoded.mask(d.box());         // the mask decoder: once per box, quick
                System.out.printf("%s: about %.0f m²%n", d.label(), mask.squareMetres(metresPerPixel));
            }
        }
        // --8<-- [end:segment]
    }

    void overlap(Mask roof, Mask trees, Mask otherRoof) {
        // --8<-- [start:overlap]
        double shaded = roof.shareCoveredBy(trees);        // 0 to 1: how much of the roof the trees cover
        Mask both = roof.or(otherRoof);                     // two outlines as one, for one area
        Mask where = roof.and(trees);                       // the pixels in both
        Box around = roof.bounds();                         // the smallest box around it, or null if empty
        // --8<-- [end:overlap]
    }

    void options() {
        // --8<-- [start:options]
        var options = GroundingDino.Options.defaults()      // keep 0.3 and up; one box of a label where boxes overlap by over 0.5
                .withLabelThreshold("shed", 0.45f)          // a word the model is less sure of needs a higher score
                .withMaxBoxShare(0.5f)                      // drop a box over half the image: a guess, not a thing
                .withCrossLabelIou(0.8f);                   // one thing found under two labels: keep the better
        // --8<-- [end:options]
    }

    void weights() {
        // --8<-- [start:weights]
        for (var w : List.of(VisionWeights.GROUNDING_DINO_TINY, VisionWeights.SAM2_1_TINY)) {
            System.out.println(w.title() + ", " + w.kind());            // "Grounding DINO tiny, object detector"
            if (!w.downloaded()) System.out.println("  fetch it with: " + w.downloadCommand());
        }
        // --8<-- [end:weights]
    }

    void images(byte[] upload, java.awt.image.BufferedImage bufferedImage) {
        // --8<-- [start:images]
        var limits = new Rgb.Limits(10L * 1024 * 1024, 4096, 16_000_000L);   // bytes, a side, pixels
        try {
            Rgb a = Rgb.decode(upload, limits);            // a PNG or JPEG from a request: sizes checked before decoding
            Rgb b = Rgb.of(bufferedImage);                 // any Java2D image
        } catch (Rgb.Refused e) {
            System.out.println("Not that image: " + e.getMessage());
        }
        // --8<-- [end:images]
    }

    void threads() {
        // --8<-- [start:threads]
        var sam = Sam2.open(VisionWeights.SAM2_1_TINY, new OrtSession.Options(4));   // 4 threads; 0 leaves ONNX Runtime's default
        // --8<-- [end:threads]
        sam.close();
    }
}
