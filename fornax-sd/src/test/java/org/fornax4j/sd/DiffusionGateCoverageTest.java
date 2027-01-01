package org.fornax4j.sd;

import org.fornax4j.Gate;
import org.fornax4j.GateProbe;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageEditRequest;
import org.fornax4j.api.ImageEditor;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.Model;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * fornax-sd's image entry points under a {@link Gate} ({@link GateProbe}'s rule): every public method of
 * {@link DiffusionProvider} and of {@link ImageMaker} and {@link ImageEditor}, driven or listed; each driven one, with
 * its prompt upsampled where it can be, decided on for its caller before anything is leased (the set, then the
 * upsampler as files run beside it), and refused as the gate refuses it. No engine loads: the upsampler is a stand-in.
 */
class DiffusionGateCoverageTest {
    @TempDir Path dir;

    static final Map<String, GateProbe.Entry> DRIVEN = new LinkedHashMap<>();
    static final Map<String, String> NO_MODEL = new LinkedHashMap<>();

    static final ImageRequest UPSAMPLED = ImageRequest.of("a fox").withSize(64, 64).withUpsample(true);

    static {
        Gate.Kind RUN = Gate.Kind.RUN;
        DRIVEN.put("ImageMaker.generate(String)", GateProbe.driven(p -> maker(p).generate("a fox"), RUN));
        DRIVEN.put("ImageMaker.generate(ImageRequest)", GateProbe.driven(p -> maker(p).generate(UPSAMPLED), RUN, RUN));
        DRIVEN.put("ImageMaker.generateAsync(ImageRequest)", GateProbe.driven(p -> maker(p).generateAsync(UPSAMPLED), RUN, RUN));
        DRIVEN.put("ImageMaker.generateAsync(ImageRequest,Consumer)",
                GateProbe.driven(p -> maker(p).generateAsync(UPSAMPLED, x -> {}), RUN, RUN));
        DRIVEN.put("ImageEditor.edit(String,Image)", GateProbe.driven(p -> editor(p).edit("make it night", image()), RUN));
        DRIVEN.put("ImageEditor.edit(ImageEditRequest)", GateProbe.driven(p -> editor(p).edit(editRequest()), RUN, RUN));
        DRIVEN.put("ImageEditor.editAsync(ImageEditRequest)", GateProbe.driven(p -> editor(p).editAsync(editRequest()), RUN, RUN));
        DRIVEN.put("ImageEditor.editAsync(ImageEditRequest,Consumer)",
                GateProbe.driven(p -> editor(p).editAsync(editRequest(), x -> {}), RUN, RUN));
        DRIVEN.put("DiffusionProvider.edit(String,ImageRequest,List)", GateProbe.driven(p -> provider(p).edit("flux3-klein",
                UPSAMPLED, List.of(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB))), RUN, RUN));
        DRIVEN.put("DiffusionProvider.editAsync(String,ImageRequest,List,Consumer)", GateProbe.driven(p -> provider(p).editAsync(
                "flux3-klein", UPSAMPLED, List.of(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)), x -> {}), RUN, RUN));
        NO_MODEL.put("Model.id()", "its name");
        NO_MODEL.put("Model.capabilities()", "its traits");
        NO_MODEL.put("Model.is(Class)", "its traits");
        NO_MODEL.put("Model.as(Class)", "a cast");
    }

    static Image image() { return new Image(ImageGeneration.png(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)), 64, 64); }

    static ImageEditRequest editRequest() {
        return ImageEditRequest.of("make it night", List.of(image())).withSize(64, 64).withUpsample(true);
    }

    static DiffusionProvider provider(GateProbe p) { return p.subject(DiffusionProvider.class); }

    static ImageMaker maker(GateProbe p) { return provider(p).open("flux3-klein").as(ImageMaker.class); }

    static ImageEditor editor(GateProbe p) { return provider(p).open("flux3-klein").as(ImageEditor.class); }

    /** A runtime over a model folder with FLUX 3 Image Klein and its prompt upsampler in it, and a provider over it. */
    GateProbe probe() {
        try {
            Path root = Files.createTempDirectory(dir, "probe");
            for (var part : ModelCatalog.require("flux3-klein").parts()) {
                Path f = root.resolve("models").resolve(part.primary().file());
                Files.createDirectories(f.getParent());
                Files.writeString(f, part.role());
            }
            for (var part : ModelCatalog.require("flux3-klein").group(ModelCatalog.UPSAMPLER).parts()) {
                Path f = root.resolve("models").resolve(part.primary().repo()).resolve(part.primary().file());
                Files.createDirectories(f.getParent());
                Files.writeString(f, part.role().equals(ModelCatalog.UPSAMPLER_PROMPTS)
                        ? "{\"t2i\": \"DRAW\", \"i2i\": \"EDIT\"}" : part.role());
            }
            FornaxHub hub = FornaxHub.builder().cacheRoot(root.resolve("hf"))
                    .modelFolders(new ModelFolders(List.of(root.resolve("models")))).offline(true).token(null).build();
            SharedState shared = new SharedState();
            LocalRuntime runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
            PromptUpsampler.Loader upsampler = new PromptUpsampler.Loader() {
                @Override public PromptUpsampler.Model load(Path gguf, Path mmproj) {
                    return new DiffusionProviderTest.StandIn().loader().load(gguf, mmproj);
                }

                @Override public long bytes(Path gguf, Path mmproj) { return 0; }
            };
            DiffusionProvider provider = new DiffusionProvider(shared, upsampler);
            return new GateProbe(runtime, provider, () -> {
                provider.close();
                shared.close();
            });
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Test void everyEntryPointIsClassified() {
        GateProbe.classified(GateProbe.entryPoints(DiffusionProvider.class, ImageMaker.class, ImageEditor.class, Model.class),
                DRIVEN, NO_MODEL);
    }

    @Test void eachIsDecidedOnForItsCallerAndRefusedAsTheGateRefuses() {
        assertEquals(List.of(), GateProbe.drive(this::probe, DRIVEN));
    }
}
