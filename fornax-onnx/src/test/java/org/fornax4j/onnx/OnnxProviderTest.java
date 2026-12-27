package org.fornax4j.onnx;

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
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Capability;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Detections;
import org.fornax4j.api.Detector;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.onnx.vision.Box;
import org.fornax4j.onnx.vision.Detection;
import org.fornax4j.onnx.vision.GroundingDino;
import org.fornax4j.onnx.vision.Rgb;

/**
 * fornax-onnx's provider without ONNX Runtime or a model: what it opens and refuses, how a request becomes Grounding
 * DINO's options, what each model refuses of a request, how either's answer becomes fornax-api's detections, and that a
 * request is checked and its image decoded before anything loads. {@code DetectorIT} runs the real models through it.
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
            assertEquals(Set.of(Capability.DETECTION), p.open("florence-2-base").capabilities());
            assertNull(p.open("sam2.1-tiny"));
            assertNull(p.open("qwen3-4b"));
            assertNull(p.open("no such model"));
            assertNull(p.open(Files.writeString(dir.resolve("model.onnx"), "x").toString()));
        }
    }

    /**
     * A downloaded detection set is listed with its trait, as a server lists its models: its size its files and what a
     * detection by its family takes besides, Grounding DINO's and Florence-2's each at least what was measured.
     */
    @Test
    void listsADownloadedDetectionSet() throws Exception {
        try (var p = provider()) {
            assertTrue(p.models().stream().noneMatch(m -> m.id().equals("grounding-dino-tiny")), "not downloaded yet");
            downloaded("grounding-dino-tiny");
            downloaded("florence-2-base");
            downloaded("sam2.1-tiny");
            var listed = p.models().stream().collect(java.util.stream.Collectors.toMap(m -> m.id(), m -> m));
            assertEquals(Set.of("grounding-dino-tiny", "florence-2-base"), listed.keySet(), "no segmentation set: " + listed);
            for (var family : Map.of("grounding-dino-tiny", OnnxProvider.GROUNDING_DINO_WORKING_BYTES,
                    "florence-2-base", OnnxProvider.FLORENCE_2_WORKING_BYTES).entrySet()) {
                var m = listed.get(family.getKey());
                assertEquals(Set.of(Capability.DETECTION), m.capabilities());
                long files = ModelCatalog.require(family.getKey()).parts().size();   // a byte a file
                assertEquals(files, m.diskBytes());
                assertEquals(files + family.getValue(), m.sizeBytes(), "its files and what a detection takes: " + family.getKey());
            }
            assertTrue(OnnxProvider.GROUNDING_DINO_WORKING_BYTES >= (3809L - 140 - 719) << 20,
                    "at least the growth measured: " + OnnxProvider.GROUNDING_DINO_WORKING_BYTES);
            assertTrue(OnnxProvider.FLORENCE_2_WORKING_BYTES >= FLORENCE_2_MEASURED, "at least the growth measured: "
                    + OnnxProvider.FLORENCE_2_WORKING_BYTES);
        }
    }

    /**
     * The most florence-2-base's process grew to beyond its idle size and its files, as measured on a server
     * ({@link OnnxProvider#FLORENCE_2_WORKING_BYTES}), with half a GB for the decoder's cache of the longest answer.
     */
    static final long FLORENCE_2_MEASURED = (4368L - 142 - 1038 + 512) << 20;

    /** A catalogue detection set's family is by its parts: Florence-2's has a decoder, Grounding DINO's none. */
    @Test
    void aSetsFamilyIsByItsParts() {
        assertEquals(OnnxProvider.Family.GROUNDING_DINO, OnnxProvider.Family.of(ModelCatalog.require("grounding-dino-tiny")));
        assertEquals(OnnxProvider.Family.FLORENCE_2, OnnxProvider.Family.of(ModelCatalog.require("florence-2-base")));
    }

    /**
     * What each model can't use is refused from its catalogue entry, nothing downloaded, each refusal naming its field
     * first as a server answers it: Grounding DINO needs labels; Florence-2 takes none, and no threshold or overlap, as it
     * scores nothing, but a cap. A name that is no detection set is the lookup's to refuse.
     */
    @Test
    void eachModelRefusesWhatItCantUse() throws Exception {
        try (var p = provider()) {
            byte[] png = png(40, 30);
            p.check("grounding-dino-tiny", DetectRequest.of(png, List.of("cup")).withThreshold(0.4f).withNmsIou(0.6f));
            assertEquals("labels is required by Grounding DINO tiny: it looks for what labels name, so give at least one; a "
                    + "model that names what it finds itself (Florence-2) takes none",
                    assertThrows(IllegalArgumentException.class, () -> p.check("grounding-dino-tiny", DetectRequest.of(png))).getMessage());
            p.check("florence-2-base", DetectRequest.of(png).withMaxDetections(3));
            p.check("FLORENCE-2-BASE", DetectRequest.of(png));
            assertEquals("labels aren't taken by Florence-2 base: it finds the things in an image and names them itself, so "
                    + "send none; to look for what labels name, use a model that takes them (Grounding DINO)",
                    assertThrows(IllegalArgumentException.class, () -> p.check("florence-2-base", DetectRequest.of(png, List.of("cup")))).getMessage());
            assertTrue(assertThrows(IllegalArgumentException.class, () -> p.check("florence-2-base",
                    DetectRequest.of(png).withThreshold(0.5f))).getMessage().startsWith("threshold isn't taken by Florence-2 base"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> p.check("florence-2-base",
                    DetectRequest.of(png).withNmsIou(0.5f))).getMessage().startsWith("nms_iou isn't taken by Florence-2 base"));
            p.check("no such model", DetectRequest.of(png));
            p.check("sam2.1-tiny", DetectRequest.of(png));
        }
    }

    /**
     * Florence-2's boxes as fornax-api's: its own labels, no score, in the order it wrote them, each corner in the image's
     * pixels, clipped to it as Grounding DINO's are; a cap keeps the first.
     */
    @Test
    void florencesBoxesAreTheApisWithNoScore() {
        var image = new Rgb(40, 30, new byte[40 * 30 * 3]);
        var boxes = new org.fornax4j.onnx.vision.Florence2.Boxes(List.of(
                new org.fornax4j.onnx.vision.Florence2.Labelled("car", new Box(1, 2, 10.5f, 20)),
                new org.fornax4j.onnx.vision.Florence2.Labelled("person", new Box(0, 0, 40, 30))));
        assertEquals(new Detections(40, 30, List.of(new Detections.Detection("car", null, 1, 2, 10.5f, 20),
                new Detections.Detection("person", null, 0, 0, 40, 30))), OnnxProvider.detections(image, boxes, DetectRequest.of(new byte[0])));
        assertEquals(new Detections(40, 30, List.of(new Detections.Detection("car", null, 1, 2, 10.5f, 20))),
                OnnxProvider.detections(image, boxes, DetectRequest.of(new byte[0]).withMaxDetections(1)));
        assertEquals(2, OnnxProvider.detections(image, boxes, DetectRequest.of(new byte[0]).withMaxDetections(Integer.MAX_VALUE))
                .detections().size(), "a cap above what it wrote keeps all");
        var past = new org.fornax4j.onnx.vision.Florence2.Boxes(List.of(
                new org.fornax4j.onnx.vision.Florence2.Labelled("car", new Box(30, 20, 1000, 2000))));
        assertEquals(List.of(new Detections.Detection("car", null, 30, 20, 40, 30)),
                OnnxProvider.detections(image, past, DetectRequest.of(new byte[0])).detections(), "clipped to the image");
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
     * ONNX Runtime failing in a run (a broken session, as a failed allocation leaves it, or any other of its errors) fails
     * the model as every engine's: fornax-core's ModelFailedException, which callers are told only as fornax-api's fixed
     * message (a server's 503), and a model the pool sees has failed, so it closes it and loads it again rather than
     * lending it broken. A run that works leaves it well.
     */
    @Test
    void anOrtFailureFailsTheModelForThePoolToLoadAgain() {
        var image = new Rgb(40, 30, new byte[40 * 30 * 3]);
        var answer = new Detections(40, 30, List.of());
        for (RuntimeException ort : List.of(new SessionBroken("the run broke the session (ONNX Runtime error code 6)"),
                new RuntimeFailure("Failed to allocate memory"))) {
            int[] runs = {0};
            boolean[] closed = {false};
            var loaded = new OnnxProvider.Loaded("Florence-2 base", () -> closed[0] = true, (i, r) -> {
                if (runs[0]++ > 0) throw ort;
                return answer;
            });
            assertEquals(answer, loaded.detect(image, DetectRequest.of(new byte[0])));
            assertFalse(loaded.failed());
            var e = assertThrows(org.fornax4j.ModelFailedException.class, () -> loaded.detect(image, DetectRequest.of(new byte[0])));
            assertEquals(ort, e.getCause());
            assertTrue(e.getMessage().startsWith("Florence-2 base failed: ONNX Runtime failed: "), e.getMessage());
            assertTrue(loaded.failed());
            assertTrue(loaded.failure().contains(ort.getMessage()), loaded.failure());
            assertFalse(org.fornax4j.api.ModelFailedException.of(e).getMessage().contains(ort.getMessage()),
                    "a caller isn't told the runtime's words");
            assertThrows(org.fornax4j.ModelFailedException.class, () -> loaded.detect(image, DetectRequest.of(new byte[0])));
            assertEquals(2, runs[0], "not run again once failed");
            loaded.close();
            assertTrue(closed[0]);
        }
    }

    /**
     * A detection runs on the CPU, through ONNX Runtime, so its model says so ({@link org.fornax4j.GpuWork#onGpu}) and its
     * calls take no turn of the GPU's gate: batch work on the GPU doesn't park for them (#914).
     */
    @Test
    void aDetectionModelIsOnTheCpu() {
        var loaded = new OnnxProvider.Loaded("Florence-2 base", () -> {}, (i, r) -> null);
        assertFalse(loaded.onGpu());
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
        assertTrue(assertThrows(IllegalArgumentException.class, () -> p.detect("grounding-dino-tiny", DetectRequest.of(png)))
                .getMessage().startsWith("labels is required by Grounding DINO tiny"), "not downloaded, and refused before it is looked for");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> p.detect("florence-2-base", DetectRequest.of(png, List.of("cup"))))
                .getMessage().startsWith("labels aren't taken by Florence-2 base"));
        assertThrows(IllegalArgumentException.class, () -> p.detect("no such model", DetectRequest.of(png, List.of("cup")).withThreshold(2)));
        byte[] header = java.util.Arrays.copyOf(png, 33);   // its signature and IHDR, and nothing to decode
        assertEquals("the image can't be read",
                assertThrows(Rgb.Refused.class, () -> p.detect("no such model", DetectRequest.of(header, List.of("cup")))).getMessage());
        downloaded("grounding-dino-tiny");
        Throwable loading = assertThrows(Throwable.class, () -> p.detect("grounding-dino-tiny", DetectRequest.of(png, List.of("cup"))));
        assertFalse(loading instanceof IllegalArgumentException, "found, and refused only as it loads: " + loading);
        downloaded("florence-2-base");
        loading = assertThrows(Throwable.class, () -> p.detect("florence-2-base", DetectRequest.of(png)));
        assertFalse(loading instanceof IllegalArgumentException, "found with no labels, and refused only as it loads: " + loading);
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

    /**
     * Each detection set it loads, either family, is opened with the options the provider hands it for its sessions'
     * workers, which carry the runtime's environment ({@code LocalRuntime.workerEnvironment}, #1273): seen by a stand-in
     * for the family's load, as no model loads here.
     */
    @Test
    void itsWorkersAreGivenTheRuntimesEnvironment() throws Exception {
        try (var p = provider()) {
            var runtime = LocalRuntime.in(shared);
            runtime.workerEnvironment(env -> env.put("HF_HOME", "/srv/models"));
            var given = new java.util.concurrent.CopyOnWriteArrayList<String>();
            p.opener = (family, f, worker) -> {
                var env = new java.util.HashMap<String, String>();
                worker.environmentEdit().accept(env);
                given.add(family + " " + env);
                return () -> {};
            };
            for (String id : List.of("grounding-dino-tiny", "florence-2-base")) {
                downloaded(id);
                p.load(runtime.models().find(id, Capability.DETECTION, false)).close();
            }
            assertEquals(List.of("GROUNDING_DINO {HF_HOME=/srv/models}", "FLORENCE_2 {HF_HOME=/srv/models}"), given);
        }
    }

    /**
     * An ONNX model opened in a worker ({@code fornax.isolation=process}) has the worker started with the options it is
     * given: stopped by their edit as the worker starts, after its environment is made and before any process.
     */
    @Test
    void aModelsWorkerIsStartedWithTheOptionsGiven() throws Exception {
        String isolation = System.setProperty("fornax.isolation", "process");
        String check = System.setProperty(org.fornax4j.MemoryCheck.PROPERTY, "off");
        try {
            var source = new OnnxModel.Source(new OnnxModel.Pinned(Files.writeString(dir.resolve("model.onnx"), "x"),
                    "0".repeat(64)));
            var given = new java.util.concurrent.CopyOnWriteArrayList<String>();
            var worker = org.fornax4j.Worker.Options.DEFAULT.withEnvironmentEdit(env -> {
                given.add("the runtime's");
                throw new IllegalStateException("stopped as the worker starts");
            });
            var e = assertThrows(IllegalStateException.class,
                    () -> OnnxModel.open(source, OrtSession.Options.defaults(), worker));
            assertEquals("stopped as the worker starts", e.getMessage());
            assertEquals(List.of("the runtime's"), given);
        } finally {
            restore("fornax.isolation", isolation);
            restore(org.fornax4j.MemoryCheck.PROPERTY, check);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
