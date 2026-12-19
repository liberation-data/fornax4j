package org.fornax4j.onnx;

import org.fornax4j.Gate;
import org.fornax4j.GateProbe;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Detector;
import org.fornax4j.api.Model;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.onnx.internal.ObjectDetections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * fornax-onnx's entry points under a {@link Gate} ({@link GateProbe}'s rule): every public method of
 * {@link OnnxProvider}, of the server's {@link ObjectDetections} and of {@link Detector}, driven or listed; each driven
 * one decided on for its caller before its lease, and refused as the gate refuses it. No engine loads: the sets' files
 * are stand-ins, and ONNX Runtime isn't asked for.
 */
class OnnxGateCoverageTest {
    @TempDir Path dir;

    /** Grounding DINO, which looks for what labels name, and Florence-2, which names what it finds itself. */
    static final String LABELLED = "grounding-dino-tiny", NAMING = "florence-2-base";

    static final Map<String, GateProbe.Entry> DRIVEN = new LinkedHashMap<>();
    static final Map<String, String> NO_MODEL = new LinkedHashMap<>();

    static final byte[] PNG = png();
    static final DetectRequest FOX = DetectRequest.of(PNG, List.of("a fox"));

    static {
        Gate.Kind RUN = Gate.Kind.RUN;
        DRIVEN.put("OnnxProvider.detect(String,DetectRequest,LoadListener)",
                GateProbe.driven(p -> provider(p).detect(LABELLED, FOX, LoadListener.NONE), RUN));
        DRIVEN.put("ObjectDetections.detect(String,DetectRequest,LoadListener)",
                GateProbe.driven(p -> ((ObjectDetections) provider(p)).detect(LABELLED, FOX, LoadListener.NONE), RUN));
        DRIVEN.put("ObjectDetections.detect(String,DetectRequest)",
                GateProbe.driven(p -> ((ObjectDetections) provider(p)).detect(LABELLED, FOX), RUN));
        DRIVEN.put("Detector.detect(DetectRequest)", GateProbe.driven(p -> detector(p, LABELLED).detect(FOX), RUN));
        DRIVEN.put("Detector.detect(byte[],List)", GateProbe.driven(p -> detector(p, LABELLED).detect(PNG, List.of("a fox")), RUN));
        DRIVEN.put("Detector.detect(byte[])", GateProbe.driven(p -> detector(p, NAMING).detect(PNG), RUN));
        for (String on : List.of("OnnxProvider", "ObjectDetections")) {
            NO_MODEL.put(on + ".unavailable()", "whether ONNX Runtime's library is here: no model is found or read");
            NO_MODEL.put(on + ".check(String,DetectRequest)", "the request checked against the set's catalogue entry alone");
        }
        NO_MODEL.put("Model.id()", "its name");
        NO_MODEL.put("Model.capabilities()", "its traits");
        NO_MODEL.put("Model.is(Class)", "its traits");
        NO_MODEL.put("Model.as(Class)", "a cast");
    }

    static byte[] png() {
        try {
            var out = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_RGB),
                    "png", out);
            return out.toByteArray();
        } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }

    static OnnxProvider provider(GateProbe p) { return p.subject(OnnxProvider.class); }

    static Detector detector(GateProbe p, String set) { return provider(p).open(set).as(Detector.class); }

    /** A runtime over its own Hugging Face cache, with both sets' files in it as stand-ins, and a provider over it. */
    GateProbe probe() {
        try {
            Path root = Files.createTempDirectory(dir, "probe");
            for (String set : List.of(LABELLED, NAMING))
                for (var part : ModelCatalog.require(set).parts()) {
                    var src = part.primary();
                    Path file = root.resolve("hf/models--" + src.repo().replace("/", "--") + "/snapshots/" + src.revision())
                            .resolve(src.file());
                    Files.createDirectories(file.getParent());
                    Files.writeString(file, part.role());
                }
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hf")).modelFolders(ModelFolders.none()).offline(true)
                    .token(null).build();
            SharedState shared = new SharedState();
            LocalRuntime runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
            OnnxProvider provider = new OnnxProvider(shared);
            return new GateProbe(runtime, provider, () -> {
                provider.close();
                shared.close();
            });
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void everyEntryPointIsClassified() {
        GateProbe.classified(GateProbe.entryPoints(OnnxProvider.class, ObjectDetections.class, Detector.class, Model.class),
                DRIVEN, NO_MODEL);
    }

    @Test void eachIsDecidedOnForItsCallerAndRefusedAsTheGateRefuses() {
        assertEquals(List.of(), GateProbe.drive(this::probe, DRIVEN));
    }
}
