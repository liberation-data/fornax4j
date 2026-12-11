package org.liberationdata.fornax.onnx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.DetectRequest;
import org.liberationdata.fornax.api.Detections;
import org.liberationdata.fornax.api.Detector;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.onnx.vision.Box;
import org.liberationdata.fornax.onnx.vision.Detection;
import org.liberationdata.fornax.onnx.vision.GroundingDino;
import org.liberationdata.fornax.onnx.vision.Rgb;

/**
 * fornax-onnx's provider without ONNX Runtime or a model: what it opens and refuses, how a request becomes Grounding
 * DINO's options and its answer fornax-api's detections, and that a request is checked and its image decoded before
 * anything loads. {@code DetectorIT} runs the real model through it.
 */
class OnnxProviderTest {

    @TempDir
    Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() {
        shared.close();
    }

    OnnxProvider provider() {
        // the runtime a Fornax's first provider makes, but over a hub of the test's own
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new OnnxProvider(shared);
    }

    /** The catalogue set's files in the test's hub, each a stand-in: here, but no model ONNX Runtime could load. */
    void downloaded(String id) throws Exception {
        for (var part : ModelCatalog.require(id).parts()) {
            var src = part.primary();
            Path file = dir.resolve("hf/models--" + src.repo().replace("/", "--") + "/snapshots/" + src.revision()).resolve(src.file());
            Files.createDirectories(file.getParent());
            Files.writeString(file, "x");
        }
    }

    static byte[] png(int width, int height) throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == OnnxProvider.Factory.class));
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            var detector = fornax.detector("grounding-dino-tiny");
            assertEquals(Set.of(Capability.DETECTION), detector.capabilities());
            assertTrue(fornax.open("grounding-dino-tiny").is(Detector.class));
        }
    }

    /**
     * The catalogue's detection sets only: a segmentation set, a model of another kind, a name naming nothing and an
     * ONNX file by path are another provider's, or none's.
     */
    @Test
    void opensCatalogueDetectionSetsOnly() throws Exception {
        try (var p = provider()) {
            assertEquals(Set.of(Capability.DETECTION), p.capabilities());
            assertEquals(Set.of(Capability.DETECTION), p.open("grounding-dino-tiny").capabilities());
            assertNull(p.open("sam2.1-tiny"));
            assertNull(p.open("qwen3-4b"));
            assertNull(p.open("no such model"));
            assertNull(p.open(Files.writeString(dir.resolve("model.onnx"), "x").toString()));
        }
    }

    /**
     * A downloaded detection set is listed with its trait, as a server lists its models: its size its files and what a
     * detection takes besides.
     */
    @Test
    void listsADownloadedDetectionSet() throws Exception {
        try (var p = provider()) {
            assertTrue(p.models().stream().noneMatch(m -> m.id().equals("grounding-dino-tiny")), "not downloaded yet");
            downloaded("grounding-dino-tiny");
            downloaded("sam2.1-tiny");
            var listed = p.models();
            assertEquals(List.of("grounding-dino-tiny"), listed.stream().map(m -> m.id()).toList(), "no segmentation set: " + listed);
            assertEquals(Set.of(Capability.DETECTION), listed.getFirst().capabilities());
            long files = ModelCatalog.require("grounding-dino-tiny").parts().size();   // a byte a file
            assertEquals(files, listed.getFirst().diskBytes());
            assertEquals(files + OnnxProvider.WORKING_BYTES, listed.getFirst().sizeBytes(), "its files and what a detection takes");
            assertTrue(OnnxProvider.WORKING_BYTES >= (3809L - 140 - 719) << 20, "at least the growth measured: " + OnnxProvider.WORKING_BYTES);
        }
    }

    /** What a request leaves out is Grounding DINO's own; what it gives is taken as it is. */
    @Test
    void aRequestsSettingsAreGroundingDinosOptions() {
        var d = GroundingDino.Options.defaults();
        assertEquals(d, OnnxProvider.options(DetectRequest.of(new byte[0], List.of("cup"))));
        var o = OnnxProvider.options(DetectRequest.of(new byte[0], List.of("cup")).withThreshold(0.4f).withMaxDetections(3).withNmsIou(0.7f));
        assertEquals(new GroundingDino.Options(0.4f, 0.7f, 3), o);
        assertEquals(new GroundingDino.Options(d.threshold(), d.nmsIou(), 7),
                OnnxProvider.options(DetectRequest.of(new byte[0], List.of("cup")).withMaxDetections(7)));
    }

    /** The model's detections as fornax-api's, in its order, with the image's size and each box's corners. */
    @Test
    void theModelsDetectionsAreTheApis() {
        var image = new Rgb(40, 30, new byte[40 * 30 * 3]);
        var found = List.of(new Detection("cup", 0.9f, new Box(1, 2, 10.5f, 20)), new Detection("swimming pool", 0.35f, new Box(0, 0, 40, 30)));
        assertEquals(new Detections(40, 30, List.of(new Detections.Detection("cup", 0.9f, 1, 2, 10.5f, 20),
                new Detections.Detection("swimming pool", 0.35f, 0, 0, 40, 30))), OnnxProvider.detections(image, found));
        assertEquals(new Detections(40, 30, List.of()), OnnxProvider.detections(image, List.of()));
    }

    /**
     * A request is refused as a server refuses it, and an image that doesn't decode too, before the model is found or
     * loaded: a model that isn't there would fail otherwise. A good request gets as far as loading the stand-in, which
     * nothing here can load; a closed provider refuses the call.
     */
    @Test
    void aRequestIsCheckedBeforeAnythingLoads() throws Exception {
        var p = provider();
        byte[] png = png(40, 30);
        assertEquals("labels is required: at least one thing to look for",
                assertThrows(IllegalArgumentException.class, () -> p.detect("no such model", DetectRequest.of(png, List.of()))).getMessage());
        assertThrows(IllegalArgumentException.class, () -> p.detect("no such model", DetectRequest.of(png, List.of("cup")).withThreshold(2)));
        byte[] header = java.util.Arrays.copyOf(png, 33);   // its signature and IHDR, and nothing to decode
        assertEquals("the image can't be read",
                assertThrows(Rgb.Refused.class, () -> p.detect("no such model", DetectRequest.of(header, List.of("cup")))).getMessage());
        downloaded("grounding-dino-tiny");
        Throwable loading = assertThrows(Throwable.class, () -> p.detect("grounding-dino-tiny", DetectRequest.of(png, List.of("cup"))));
        assertFalse(loading instanceof IllegalArgumentException, "found, and refused only as it loads: " + loading);
        p.close();
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class,
                () -> p.detect("grounding-dino-tiny", DetectRequest.of(png, List.of("cup")))).getMessage());
    }

    /**
     * Whether detection can run is whether ONNX Runtime's library loads: where it doesn't (the build's default, with no
     * natives jar or library named), the provider says why, naming the library, rather than failing; and says the same
     * when asked again.
     */
    @Test
    void saysWhyDetectionCantRunOnlyWithoutTheLibrary() {
        var p = provider();
        boolean loads;
        try {
            Ort.shared();
            loads = true;
        } catch (UnsatisfiedLinkError | RuntimeException e) {
            loads = false;
        }
        String why = p.unavailable();
        assertEquals(loads, why == null, why);
        if (!loads) assertTrue(why.contains("onnxruntime"), why);
        assertEquals(why, p.unavailable());
    }

    /**
     * A JPEG a phone stored turned is looked at the way it is seen, so its boxes are in the pixels of the picture a
     * person sees: 40 by 30 stored, with EXIF orientation 6 (a quarter turn), is 30 by 40.
     */
    @Test
    void aTurnedJpegIsDecodedUpright() throws Exception {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB), "jpeg", out);
        byte[] stored = out.toByteArray();
        var turned = new ByteArrayOutputStream();
        turned.write(stored, 0, 2);   // SOI, then an APP1 whose EXIF says orientation 6
        turned.writeBytes(new byte[] {(byte) 0xFF, (byte) 0xE1, 0, 30, 'E', 'x', 'i', 'f', 0, 0, 'I', 'I', 42, 0, 8, 0, 0, 0,
            1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0});
        turned.write(stored, 2, stored.length - 2);
        Rgb upright = Rgb.decodeUpright(turned.toByteArray(), OnnxProvider.LIMITS);
        assertEquals(Map.of("w", 30, "h", 40), Map.of("w", upright.width(), "h", upright.height()));
        Rgb asStored = Rgb.decode(turned.toByteArray(), OnnxProvider.LIMITS);
        assertEquals(Map.of("w", 40, "h", 30), Map.of("w", asStored.width(), "h", asStored.height()));
    }
}
