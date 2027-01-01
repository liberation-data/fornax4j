package org.fornax4j.sd;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.LocalModels;
import org.fornax4j.LocalRuntime;
import org.fornax4j.UnknownModelException;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ImageEditor;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.UnsupportedCapabilityException;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.TextEncoders;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** fornax-sd's provider without a model or the native library: what it opens, refuses and asks the engine for. */
class DiffusionProviderTest {
    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    /** The runtime {@link #provider} made: its settings and its pool. */
    LocalRuntime runtime;

    DiffusionProvider provider() {
        // the runtime a Fornax's first provider makes, but over a hub of the test's own
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).token(null).build();
        runtime = shared.get(LocalRuntime.class, () -> new LocalRuntime(LocalRuntime.Settings.defaults(hub)));
        return new DiffusionProvider(shared);
    }

    /** {@link #provider()}, its prompt upsampler loaded by {@code upsamplers}. */
    DiffusionProvider provider(PromptUpsampler.Loader upsamplers) {
        provider().close();   // the runtime, made as provider() makes it
        return new DiffusionProvider(shared, upsamplers);
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == DiffusionProvider.Factory.class));
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertEquals(Set.of(Capability.IMAGE, Capability.IMAGE_EDIT), fornax.imageMaker("flux2-klein").capabilities());
        }
    }

    @Test
    void opensImageSetsOnly() throws Exception {
        try (var p = provider()) {
            assertEquals(Set.of(Capability.IMAGE, Capability.IMAGE_EDIT), p.capabilities());
            assertEquals(Set.of(Capability.IMAGE, Capability.IMAGE_EDIT), p.open("FLUX2-KLEIN").capabilities(), "it edits too");
            assertEquals(Set.of(Capability.IMAGE), p.open("image:z-image-turbo").capabilities());
            assertNull(p.open("kokoro"));
            assertNull(p.open("qwen3-4b"));
            assertNull(p.open("org/name:TAG"));
            assertNull(p.open(Files.writeString(dir.resolve("model.gguf"), "not loaded").toString()));
        }
    }

    /** As on a server, which lists it with image_edit alone: it needs an image to edit, so draws nothing from a prompt. */
    @Test
    void aSetThatEditsAnImageHasNoTraitToDrawWith() {
        try (var p = provider()) {
            var edit = p.open("qwen-image-edit");
            assertEquals(Set.of(Capability.IMAGE_EDIT), edit.capabilities());
            var e = assertThrows(UnsupportedCapabilityException.class, () -> edit.as(ImageMaker.class));
            assertEquals("qwen-image-edit has no IMAGE; it has IMAGE_EDIT", e.getMessage());
            assertThrows(UnsupportedCapabilityException.class, () -> ((ImageMaker) edit).generate("a kiln"));
        }
    }

    @Test
    void refusesARequestBeforeLoadingAnything() {
        try (var p = provider()) {
            // no native library here: a call that got as far as loading would fail with UnsatisfiedLinkError
            ImageMaker m = p.open("flux2-klein").as(ImageMaker.class);
            assertEquals("prompt is required", assertThrows(IllegalArgumentException.class, () -> m.generate(" ")).getMessage());
            assertThrows(IllegalArgumentException.class, () -> m.generate(ImageRequest.of("a").withSize(64, 72)));
            assertThrows(IllegalArgumentException.class, () -> m.generateAsync(ImageRequest.of("a").withSteps(101)));
            assertEquals("seed must be a whole number (0 or more)",
                    assertThrows(IllegalArgumentException.class, () -> m.generate(ImageRequest.of("a").withSeed(-1))).getMessage());
            var file = assertThrows(IllegalArgumentException.class, () -> m.generate("a <image:/etc/passwd>"));
            assertTrue(file.getMessage().startsWith("prompt may not name a file"), file.getMessage());
        }
    }

    /**
     * An edit is refused before anything loads (no native library here: one that got as far would fail with
     * UnsatisfiedLinkError) for a set that edits nothing, no images or more than the set takes, and a request a draw
     * refuses; and once the provider is closed.
     */
    @Test
    void refusesAnEditBeforeLoadingAnything() {
        var image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        var request = ImageRequest.of("make it night").withSize(64, 64).withSeed(1);
        var p = provider();
        try (p) {
            var none = assertThrows(IllegalArgumentException.class, () -> p.edit("z-image-turbo", request, List.of(image)));
            assertEquals("z-image-turbo draws from a prompt alone and edits no image; the image sets that edit are flux2-klein, "
                    + "flux3-klein, qwen-image-edit", none.getMessage());
            assertEquals("qwen-image-edit edits an image: give it at least one",
                    assertThrows(IllegalArgumentException.class, () -> p.edit("qwen-image-edit", request, List.of())).getMessage());
            assertEquals("qwen-image-edit takes at most 3 reference images, not 4", assertThrows(IllegalArgumentException.class,
                    () -> p.edit("qwen-image-edit", request, List.of(image, image, image, image))).getMessage());
            assertEquals("flux2-klein takes at most 4 reference images, not 5", assertThrows(IllegalArgumentException.class,
                    () -> p.edit("flux2-klein", request, List.of(image, image, image, image, image))).getMessage());
            var unknown = assertThrows(IllegalArgumentException.class, () -> p.edit("no-such-model", request, List.of(image)));
            assertTrue(unknown.getMessage().startsWith("No model set named no-such-model"), unknown.getMessage());
            // the provider's async edit (what Fornax4j Server streams an edit with) refuses as the blocking one does, here
            assertEquals("qwen-image-edit edits an image: give it at least one", assertThrows(IllegalArgumentException.class,
                    () -> p.editAsync("qwen-image-edit", request, List.of(), x -> {})).getMessage());
            assertEquals("qwen-image-edit takes at most 3 reference images, not 4", assertThrows(IllegalArgumentException.class,
                    () -> p.editAsync("qwen-image-edit", request, List.of(image, image, image, image), x -> {})).getMessage());
            assertThrows(NullPointerException.class, () -> p.editAsync("qwen-image-edit", request, List.of(image), null));
            // at each set's most, taken (ModelCatalog.maxRefImages)
            ImageGeneration.checkRefImages(ModelCatalog.require("qwen-image-edit"), 3);
            ImageGeneration.checkRefImages(ModelCatalog.require("flux2-klein"), 4);
            assertEquals("steps can be at most 100", assertThrows(IllegalArgumentException.class,
                    () -> p.edit("qwen-image-edit", request.withSteps(101), List.of(image))).getMessage());
            var file = assertThrows(IllegalArgumentException.class,
                    () -> p.edit("qwen-image-edit", ImageRequest.of("a <image:/etc/passwd>"), List.of(image)));
            assertTrue(file.getMessage().startsWith("prompt may not name a file"), file.getMessage());
            // the prompt's length is a draw's (Requests.imagePrompt), checked before the set is looked at: even one that
            // edits nothing, or none, is refused for it
            var tooLong = ImageRequest.of("a".repeat(Requests.MAX_IMAGE_PROMPT + 1)).withSize(64, 64);
            for (String model : List.of("qwen-image-edit", "z-image-turbo", "no-such-model"))
                assertEquals("prompt can be at most 4000 characters", assertThrows(IllegalArgumentException.class,
                        () -> p.edit(model, tooLong, List.of(image)), model).getMessage());
        }
        assertEquals("this Fornax is closed",
                assertThrows(IllegalStateException.class, () -> p.edit("qwen-image-edit", request, List.of(image))).getMessage());
    }

    /** An edit that names no size is the first image's, fitted to a size a request may have; a reference too large is scaled down. */
    @Test
    void sizesAnEditByItsImageAndScalesALargeReferenceDown() {
        assertEquals(new java.awt.Dimension(1024, 768), ImageGeneration.sizeFor(1024, 768), "as it is");
        assertEquals(new java.awt.Dimension(992, 592), ImageGeneration.sizeFor(1000, 600), "multiples of 16");
        var big = ImageGeneration.sizeFor(4000, 3000);   // 12 megapixels: scaled to at most 4, its shape kept
        assertTrue((long) big.width * big.height <= org.fornax4j.api.internal.Requests.MAX_IMAGE_PIXELS, big.toString());
        assertEquals(4.0 / 3, (double) big.width / big.height, 0.02);
        assertEquals(new java.awt.Dimension(4096, 64), ImageGeneration.sizeFor(100_000, 10), "each side within 64 to 4096");
        for (var d : List.of(ImageGeneration.sizeFor(1, 1), ImageGeneration.sizeFor(5000, 5000), ImageGeneration.sizeFor(17, 9000)))
            org.fornax4j.api.internal.Requests.imageSize(d.width, d.height);   // a size a request may have

        var small = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
        assertSame(small, ImageGeneration.reference(small), "kept as it is");
        var scaled = ImageGeneration.reference(new BufferedImage(4000, 3000, BufferedImage.TYPE_INT_ARGB));
        assertTrue((long) scaled.getWidth() * scaled.getHeight() <= org.fornax4j.api.internal.Requests.MAX_IMAGE_PIXELS);
        assertEquals(4.0 / 3, (double) scaled.getWidth() / scaled.getHeight(), 0.01);
        // 1 x 5 million: its width can't shrink below 1, so its height alone keeps it within the limit
        var thin = ImageGeneration.reference(new BufferedImage(1, 5_000_000, BufferedImage.TYPE_BYTE_BINARY));
        assertEquals(1, thin.getWidth());
        assertTrue(thin.getHeight() <= org.fornax4j.api.internal.Requests.MAX_IMAGE_PIXELS, "" + thin.getHeight());
        var flat = ImageGeneration.reference(new BufferedImage(5_000_000, 1, BufferedImage.TYPE_BYTE_BINARY));
        assertEquals(1, flat.getHeight());
        assertTrue(flat.getWidth() <= org.fornax4j.api.internal.Requests.MAX_IMAGE_PIXELS, "" + flat.getWidth());
    }

    /**
     * A reference scaled down reaches the engine as one under the limit does (GreyLevels.rgb): a grey image's levels as
     * stored, not brightened to sRGB (100 stays 100, not 168), and a transparent pixel's colour, its alpha dropped,
     * not blackened.
     */
    @Test
    void aScaledReferenceKeepsGreyLevelsAndDropsAlphaAsAnUnscaledOne() {
        int side = 2100;   // 4.4 megapixels: scaled down
        for (int type : List.of(BufferedImage.TYPE_BYTE_GRAY, BufferedImage.TYPE_USHORT_GRAY)) {
            var grey = new BufferedImage(side, side, type);
            int level = type == BufferedImage.TYPE_BYTE_GRAY ? 100 : 100 << 8;
            for (int y = 0; y < side; y++) for (int x = 0; x < side; x++) grey.getRaster().setSample(x, y, 0, level);
            byte[] small = org.fornax4j.GreyLevels.rgb(grey.getSubimage(0, 0, 64, 64));
            byte[] scaled = org.fornax4j.GreyLevels.rgb(ImageGeneration.reference(grey));
            assertEquals(100, small[0] & 0xff);
            assertEquals(small[0] & 0xff, scaled[scaled.length / 2] & 0xff, 1, "grey type " + type);
        }
        var clear = new BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < side; y++) for (int x = 0; x < side; x++) clear.setRGB(x, y, 0x00_c0_40_20);
        byte[] small = org.fornax4j.GreyLevels.rgb(clear.getSubimage(0, 0, 64, 64));
        byte[] scaled = org.fornax4j.GreyLevels.rgb(ImageGeneration.reference(clear));
        int mid = scaled.length / 2 / 3 * 3;
        assertArrayEquals(new byte[] {small[0], small[1], small[2]}, new byte[] {scaled[mid], scaled[mid + 1], scaled[mid + 2]});
        assertEquals(0xc0, small[0] & 0xff);

        // grey with alpha, as ImageIO reads such a PNG: its levels as stored, alpha dropped
        var cm = new java.awt.image.ComponentColorModel(java.awt.color.ColorSpace.getInstance(java.awt.color.ColorSpace.CS_GRAY),
                true, false, java.awt.Transparency.TRANSLUCENT, java.awt.image.DataBuffer.TYPE_BYTE);
        var greyAlpha = new BufferedImage(cm, cm.createCompatibleWritableRaster(side, side), false, null);
        for (int y = 0; y < side; y++) for (int x = 0; x < side; x++) greyAlpha.getRaster().setPixel(x, y, new int[] {100, 0});
        byte[] scaledGrey = org.fornax4j.GreyLevels.rgb(ImageGeneration.reference(greyAlpha));
        assertEquals(org.fornax4j.GreyLevels.rgb(greyAlpha.getSubimage(0, 0, 64, 64))[0] & 0xff,
                scaledGrey[scaledGrey.length / 2] & 0xff, 1, "grey with alpha");
    }

    @Test
    void aClosedProviderRefusesCalls() {
        var p = provider();
        ImageMaker m = p.open("flux2-klein").as(ImageMaker.class);
        p.close();
        assertEquals("this Fornax is closed", assertThrows(IllegalStateException.class, () -> m.generate("a kiln")).getMessage());
        assertThrows(IllegalStateException.class, () -> m.generateAsync(ImageRequest.of("a kiln")));
    }

    /** What the server asks the engine for: the set's own steps and guidance, a seed for each image after the first. */
    @Test
    void asksTheEngineForWhatAServerWould() {
        var set = ModelCatalog.require("flux2-klein");
        List<DiffusionModel.Request> r = DiffusionProvider.requests("flux2-klein", ImageRequest.of("a kiln").withSize(256, 128)
                .withN(3).withSeed(41));
        assertEquals(ImageGeneration.requests(set, "a kiln", 256, 128, null, null, 41, 3), r);
        assertEquals(List.of(41L, 42L, 43L), r.stream().map(DiffusionModel.Request::seed).toList());
        assertEquals(ModelCatalog.imageSteps(set), r.getFirst().steps());
        assertEquals(ModelCatalog.imageCfg(set), r.getFirst().cfg());
        var given = DiffusionProvider.requests("flux2-klein", ImageRequest.of("a kiln").withSteps(4).withCfgScale(1.5)).getFirst();
        assertEquals(4, given.steps());
        assertEquals(1.5, given.cfg());
        assertTrue(given.seed() >= 0 && given.seed() < Integer.MAX_VALUE, "a random seed, as a server picks: " + given.seed());
    }

    /** An image set's files on disk, each in the model folder under its own name: stand-ins, not the model. */
    void onDisk(String set) throws Exception {
        for (var part : ModelCatalog.require(set).parts()) {
            Path f = dir.resolve("models").resolve(part.primary().file());
            Files.createDirectories(f.getParent());
            Files.writeString(f, part.role());
        }
    }

    /** FLUX 3 Image Klein's prompt upsampler on disk, in a model folder named for each file's repo, prompts small stand-ins. */
    void upsamplerOnDisk() throws Exception {
        for (var part : ModelCatalog.require("flux3-klein").group(ModelCatalog.UPSAMPLER).parts()) {
            Path f = dir.resolve("models").resolve(part.primary().repo()).resolve(part.primary().file());
            Files.createDirectories(f.getParent());
            Files.writeString(f, part.role().equals(ModelCatalog.UPSAMPLER_PROMPTS) ? "{\"t2i\": \"DRAW\", \"i2i\": \"EDIT\"}" : part.role());
        }
    }

    /** A stand-in for the upsampler: what it was asked, with how many images, and whether it was freed after. */
    static final class StandIn implements PromptUpsampler.Model {
        final List<String> asked = new java.util.ArrayList<>();
        final List<Integer> images = new java.util.ArrayList<>();
        volatile String caption = "A detailed caption.";
        volatile int loads;
        volatile boolean closed;

        PromptUpsampler.Loader loader() {
            return (gguf, mmproj) -> {
                loads++;
                closed = false;
                return this;
            };
        }

        @Override public String chatJson(String requestJson, List<BufferedImage> imgs) {
            asked.add(requestJson);
            images.add(imgs.size());
            return "{\"message\": {\"content\": " + org.fornax4j.Json.quote(caption) + "}}";
        }

        @Override public void close() { closed = true; }

        String system() {
            return (String) org.fornax4j.Json.get(org.fornax4j.Json.parse(asked.getLast()), "messages", 0, "content");
        }
    }

    /**
     * A request that asks to be upsampled (#825) is refused before anything loads, the upsampler never downloaded: for a
     * set without one (naming those with one), and for one whose upsampler isn't on disk (an unknown model). With it on
     * disk, it isn't loaded for a set that can't be had: only once the set is found.
     */
    @Test
    void upsamplingIsRefusedBeforeAnythingLoadsAndNeverDownloads() throws Exception {
        var model = new StandIn();
        try (var p = provider(model.loader())) {
            ImageMaker flux2 = p.open("flux2-klein").as(ImageMaker.class);
            assertEquals("flux2-klein has no prompt upsampler; flux3-klein has one", assertThrows(IllegalArgumentException.class,
                    () -> flux2.generate(ImageRequest.of("a fox").withUpsample(true))).getMessage());
            ImageMaker flux3 = p.open("flux3-klein").as(ImageMaker.class);
            var missing = assertThrows(UnknownModelException.class, () -> flux3.generate(ImageRequest.of("a fox").withUpsample(true)));
            assertEquals("flux3-klein's prompt upsampler is not downloaded: pull it with fornax pull flux3-klein --with pup",
                    missing.getMessage());
            var image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
            assertThrows(UnknownModelException.class, () -> p.edit("flux3-klein", ImageRequest.of("make it night")
                    .withSize(64, 64).withUpsample(true), List.of(image)));
            assertThrows(UnknownModelException.class, () -> flux3.generateAsync(ImageRequest.of("a fox").withUpsample(true)));
            assertFalse(Files.exists(dir.resolve("hf")), "nothing in the cache");

            upsamplerOnDisk();   // the set itself isn't (and the hub is offline): it is fetched first, and the upsampler never loads
            var notHere = assertThrows(java.io.UncheckedIOException.class,
                    () -> flux3.generate(ImageRequest.of("a fox").withUpsample(true)));
            assertTrue(notHere.getMessage().contains("flux3-image-klein-Q8_0.gguf is not on disk"), notHere.getMessage());
            assertEquals(0, model.loads);
        }
    }

    /**
     * Upsampled once the set is found and before it is leased: the upsampler loaded, asked to draw (or to edit, with the
     * images) and freed whatever it answered, the pool's budget given back. A caption that is empty or too long to draw
     * fails the call as the model's fault (IllegalStateException), and one the engine would refuse fails it before the
     * set loads; asynchronously alike. No native library here: a call that got as far as loading the set would fail
     * otherwise.
     */
    @Test
    void upsamplingAsksTheUpsamplerAndFreesItBeforeTheSetIsLeased() throws Exception {
        onDisk("flux3-klein");
        upsamplerOnDisk();
        var model = new StandIn();
        try (var p = provider(model.loader())) {
            ImageMaker flux3 = p.open("flux3-klein").as(ImageMaker.class);
            model.caption = "a".repeat(org.fornax4j.api.internal.Requests.MAX_IMAGE_PROMPT + 1);
            var tooLong = assertThrows(PromptUpsampler.TooLongException.class,
                    () -> flux3.generate(ImageRequest.of("a fox").withSize(64, 64).withUpsample(true)));
            assertEquals("the upsampled prompt is 4001 characters, more than the 4000 the image model takes", tooLong.getMessage());
            assertEquals(1, model.loads);
            assertTrue(model.closed, "freed");
            assertEquals("DRAW", model.system());
            assertEquals(List.of(0), model.images);
            assertEquals(0, runtime.pool().loadedBytes(), "nothing loaded");

            model.caption = " ";
            assertEquals("the prompt upsampler gave no prompt", assertThrows(IllegalStateException.class,
                    () -> flux3.generate(ImageRequest.of("a fox").withSize(64, 64).withUpsample(true))).getMessage());
            assertTrue(model.closed);

            // the engine's own refusal of the caption, before the set loads: the requests are made with it there
            model.caption = "a fox <image:/etc/passwd>";
            var image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
            var file = assertThrows(IllegalArgumentException.class, () -> p.edit("flux3-klein",
                    ImageRequest.of("make it night").withSize(64, 64).withUpsample(true), List.of(image)));
            assertTrue(file.getMessage().startsWith("prompt may not name a file"), file.getMessage());
            assertEquals("EDIT", model.system(), "an edit: asked with the images");
            assertEquals(1, model.images.getLast());
            assertTrue(model.closed);

            model.caption = "a".repeat(org.fornax4j.api.internal.Requests.MAX_IMAGE_PROMPT + 1);
            var heard = new java.util.concurrent.CopyOnWriteArrayList<org.fornax4j.api.Progress>();
            var async = flux3.generateAsync(ImageRequest.of("a fox").withSize(64, 64).withSteps(3).withN(2)
                    .withUpsample(true), heard::add);
            var failed = assertThrows(java.util.concurrent.ExecutionException.class, () -> async.get(30, java.util.concurrent.TimeUnit.SECONDS));
            assertInstanceOf(PromptUpsampler.TooLongException.class, failed.getCause());
            assertEquals(List.of(new org.fornax4j.api.Progress(0, 6, "Rewriting the prompt")), heard,
                    "told of the rewriting, of two images' three steps each");

            // a listener that throws fails the call, before the upsampler loads
            int loads = model.loads;
            var listenerFailed = new IllegalStateException("the listener failed");
            var refused = flux3.generateAsync(ImageRequest.of("a fox").withSize(64, 64).withUpsample(true),
                    p2 -> { throw listenerFailed; });
            assertSame(listenerFailed, assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> refused.get(30, java.util.concurrent.TimeUnit.SECONDS)).getCause());
            assertEquals(loads, model.loads, "the upsampler wasn't loaded");
            ImageEditor editor = p.open("flux3-klein").as(ImageEditor.class);
            var png = org.fornax4j.api.Image.of(ImageGeneration.png(image));
            heard.clear();
            var asyncEdit = editor.editAsync(org.fornax4j.api.ImageEditRequest.of("make it night", List.of(png))
                    .withN(3).withSteps(2).withUpsample(true), heard::add);
            assertInstanceOf(PromptUpsampler.TooLongException.class, assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> asyncEdit.get(30, java.util.concurrent.TimeUnit.SECONDS)).getCause());
            assertEquals(List.of(new org.fornax4j.api.Progress(0, 6, "Rewriting the prompt")), heard,
                    "an edit counted as a draw: three images' two steps each");
            assertEquals("EDIT", model.system());
            assertEquals(5, model.loads, "loaded for each request, and freed after each");
            assertThrows(NullPointerException.class, () -> flux3.generateAsync(ImageRequest.of("a fox"), null));
            assertThrows(NullPointerException.class, () -> editor.editAsync(
                    org.fornax4j.api.ImageEditRequest.of("make it night", List.of(png)), null));
            assertEquals(5, model.loads, "refused before anything loads");
            assertTrue(model.closed);
            assertEquals(0, runtime.pool().loadedBytes());
        }
    }

    /** A GGUF text encoder's header alone: its architecture, width and layers ({@link TextEncoders#shape}). */
    Path encoder(Path file, String arch, long width, long layers) throws Exception {
        Files.createDirectories(file.getParent());
        return Files.write(file, GgufHeaderTest.gguf("general.architecture", arch, arch + ".embedding_length", width,
                arch + ".block_count", layers));
    }

    /** flux2-klein "downloaded" into the model folder: headers alone, its own text encoder of the shape given. */
    Path flux2Klein(String arch, long width, long layers) throws Exception {
        Path own = null;
        for (var part : ModelCatalog.require("flux2-klein").parts()) {
            Path f = dir.resolve("models").resolve(part.primary().file());
            if (part.role().equals("llm")) own = encoder(f, arch, width, layers);
            else Files.write(Files.createDirectories(f.getParent()).resolve(f.getFileName()), GgufHeaderTest.gguf("general.architecture", "flux"));
        }
        return own;
    }

    /**
     * A text encoder that isn't on disk is an unknown model, before the set is looked up or fetched: nothing is
     * downloaded for it though this Fornax downloads models (the hub is offline: a fetch would fail otherwise), for a
     * draw or an edit, sync or async (#758).
     */
    @Test
    void aTextEncoderNotOnDiskIsUnknownAndNothingIsDownloaded() {
        var image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        var request = ImageRequest.of("a kiln").withSize(64, 64).withTextEncoder("someone/enc-GGUF:Q8_0");
        try (var p = provider()) {
            assertTrue(runtime.settings().allowDownloads(), "downloads allowed: still none for the encoder");
            ImageMaker m = p.open("flux2-klein").as(ImageMaker.class);
            for (org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable>of(
                    () -> m.generate(request), () -> m.generateAsync(request), () -> p.edit("flux2-klein", request, List.of(image)),
                    () -> m.generate(request.withTextEncoder(dir.resolve("gone.gguf").toString())))) {
                var e = assertThrows(UnknownModelException.class, call);
                assertTrue(e.getMessage().startsWith("no text encoder "), e.getMessage());
                assertTrue(e.getMessage().endsWith("a request's text encoder is never downloaded"), e.getMessage());
            }
            assertFalse(Files.exists(dir.resolve("hf")), "nothing fetched into the cache");
            assertTrue(runtime.pool().entries().isEmpty(), "nothing loaded");
        }
    }

    /**
     * A text encoder of another shape than the set's own is refused naming both, in the words the CLI gives, once the
     * set is found and before it loads (no native library here: a call that got as far as loading would fail with
     * UnsatisfiedLinkError) (#758).
     */
    @Test
    void aTextEncoderOfAnotherShapeIsRefusedBeforeAnythingLoads() throws Exception {
        Path own = flux2Klein("qwen3", 2560, 36);
        Path other = encoder(dir.resolve("big.gguf"), "qwen3", 4096, 36);
        var image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        var request = ImageRequest.of("a kiln").withSize(64, 64).withTextEncoder(other.toString());
        String words = TextEncoders.refusal("flux2-klein", own, other).orElseThrow();
        assertTrue(words.contains("4096 wide, 36 layers") && words.contains("2560 wide, 36 layers"), words);
        try (var p = provider()) {
            ImageMaker m = p.open("flux2-klein").as(ImageMaker.class);
            assertEquals(words, assertThrows(IllegalArgumentException.class, () -> m.generate(request)).getMessage());
            assertEquals(words, assertThrows(IllegalArgumentException.class,
                    () -> p.edit("flux2-klein", request, List.of(image))).getMessage());
            var notOne = assertThrows(IllegalArgumentException.class, () -> m.generate(request.withTextEncoder(
                    Files.writeString(dir.resolve("notes.txt"), "hello").toString())));
            assertTrue(notOne.getMessage().startsWith("notes.txt isn't a text encoder Fornax4j can read"), notOne.getMessage());
            assertTrue(runtime.pool().entries().isEmpty(), "nothing loaded");
        }
    }

    /**
     * The set with another text encoder is another model in the pool: its key the set's with the encoder's real path,
     * so a request with it and one without never share a loaded model, and two with the same file, however each names
     * it, do (#758).
     */
    @Test
    void aSetWithAnotherTextEncoderIsKeyedByItsFile() throws Exception {
        provider().close();   // the runtime, without a gate
        Path own = flux2Klein("qwen3", 2560, 36);
        Path tuned = encoder(dir.resolve("tuned.gguf"), "qwen3", 2560, 36), again = encoder(dir.resolve("again.gguf"), "qwen3", 2560, 36);
        Path link = Files.createSymbolicLink(dir.resolve("link.gguf"), tuned);
        var set = ModelCatalog.require("flux2-klein");
        var files = new java.util.LinkedHashMap<String, Path>();
        for (var part : set.parts()) files.put(part.role(), dir.resolve("models").resolve(part.primary().file()));
        var found = new LocalModels.Found(LocalModels.key(Capability.IMAGE, "flux2-klein"), "flux2-klein", Capability.IMAGE, files, set);
        assertEquals(own, found.file("llm"));
        var withTuned = ImageGeneration.withTextEncoder(runtime, found, tuned);
        assertNotEquals(found.key(), withTuned.key(), "never the set with its own");
        assertEquals(withTuned.key(), ImageGeneration.withTextEncoder(runtime, found, link).key(), "the same file, however named");
        Files.createDirectories(dir.resolve("x"));
        assertEquals(withTuned.key(), ImageGeneration.withTextEncoder(runtime, found, dir.resolve("x/../tuned.gguf")).key());
        assertNotEquals(withTuned.key(), ImageGeneration.withTextEncoder(runtime, found, again).key(), "another file of the same shape");
        assertEquals(tuned.toRealPath(), withTuned.file("llm"), "what ImageGeneration.load gives the engine as its llm");
        assertEquals(found.file("vae"), withTuned.file("vae"));
        assertEquals("flux2-klein", withTuned.id());
        assertTrue(withTuned.key().startsWith(found.key() + LocalModels.VARIANT), withTuned.key());
    }

    @Test
    void encodesAPngThatReadsBackAsTheImage() throws Exception {
        var image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, 0xff8800);
        image.setRGB(2, 1, 0x0011ff);
        byte[] png = ImageGeneration.png(image);
        assertArrayEquals(png, ImageGeneration.png(image), "the same image, the same bytes");
        BufferedImage back = ImageIO.read(new ByteArrayInputStream(png));
        assertEquals(3, back.getWidth());
        assertEquals(0xff8800, back.getRGB(0, 0) & 0xffffff);
        assertEquals(0x0011ff, back.getRGB(2, 1) & 0xffffff);
    }

    // ---- with a gate ----

    /** The upsampler's model file, as the catalogue names it. */
    static String upsamplerGguf() {
        return ModelCatalog.require("flux3-klein").group(ModelCatalog.UPSAMPLER).parts().stream()
                .filter(x -> x.role().equals(ModelCatalog.UPSAMPLER_MODEL)).findFirst().orElseThrow().primary().file();
    }

    /**
     * With a gate, the prompt upsampler is decided on as files run beside the set (no use), after the set and before
     * any of its files is read or loaded; refused, it never loads, and the refusal is what the caller gets.
     */
    @Test
    void withAGateTheUpsamplerIsDecidedOnBeforeItLoads() throws Exception {
        onDisk("flux3-klein");
        upsamplerOnDisk();
        var model = new StandIn();
        List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        PromptUpsampler.Loader loader = new PromptUpsampler.Loader() {
            @Override public PromptUpsampler.Model load(Path gguf, Path mmproj) {
                events.add("load " + gguf.getFileName());
                return model.loader().load(gguf, mmproj);
            }

            @Override public long bytes(Path gguf, Path mmproj) { return 0; }
        };
        String gguf = Path.of(upsamplerGguf()).getFileName().toString();
        try (var p = provider(loader)) {
            org.fornax4j.Gate[] rules = {(m, k) -> events.add(k + (m.use().isPresent() ? " set" : " beside") + " "
                    + m.files().stream().map(f -> f.onDisk().map(x -> x.getFileName().toString()).orElse("?")).toList())};
            runtime.gate((m, k) -> rules[0].check(m, k));   // set once: what it decides changes below
            ImageMaker flux3 = p.open("flux3-klein").as(ImageMaker.class);
            model.caption = "a".repeat(Requests.MAX_IMAGE_PROMPT + 1);   // stops the call before the set loads
            assertThrows(PromptUpsampler.TooLongException.class,
                    () -> flux3.generate(ImageRequest.of("a fox").withSize(64, 64).withUpsample(true)));
            assertEquals(3, events.size(), events.toString());
            assertTrue(events.get(1).startsWith("RUN beside") && events.get(1).contains(gguf), events.toString());
            assertEquals("load " + gguf, events.get(2));

            events.clear();
            rules[0] = (m, k) -> {
                if (m.use().isEmpty()) throw new org.fornax4j.GateRefusedException(m, k, "not the upsampler");
            };
            assertThrows(org.fornax4j.GateRefusedException.class,
                    () -> flux3.generate(ImageRequest.of("a fox").withSize(64, 64).withUpsample(true)));
            var async = flux3.generateAsync(ImageRequest.of("a fox").withSize(64, 64).withUpsample(true), x -> {});
            var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> async.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertInstanceOf(org.fornax4j.GateRefusedException.class, e.getCause());
            assertEquals(List.of(), events, "never loaded");
            assertEquals(1, model.loads);
        }
    }

    /**
     * The prompt upsampler, loaded beside the set rather than as a model of the pool, is still one of the runtime's
     * loads: the worker it makes (llama.cpp's, as {@code fornax.isolation=process} asks) is started with the options the
     * provider hands it, which give it the runtime's environment, as the shared server gives its workers its locations
     * (#1273). The worker's start is stopped by a JVM argument no process can have, after its environment is made and
     * before any process starts.
     */
    @Test
    void theUpsamplersWorkerIsGivenTheRuntimesEnvironment() throws Exception {
        onDisk("flux3-klein");
        upsamplerOnDisk();
        var model = new StandIn();
        List<String> given = new java.util.concurrent.CopyOnWriteArrayList<>();
        PromptUpsampler.Loader loader = new PromptUpsampler.Loader() {
            @Override public PromptUpsampler.Model load(Path gguf, Path mmproj) {
                throw new AssertionError("loaded without the runtime's worker options");
            }

            @Override public PromptUpsampler.Model load(Path gguf, Path mmproj, org.fornax4j.Worker.Options worker) {
                try (var w = new org.fornax4j.Worker("upsampler", worker.withJvmArgs("no\0argument"))) {
                    assertThrows(RuntimeException.class, () -> w.open("none", null));
                }
                return model.loader().load(gguf, mmproj);
            }

            @Override public long bytes(Path gguf, Path mmproj) { return 0; }
        };
        try (var p = provider(loader)) {
            runtime.workerEnvironment(env -> given.add("the runtime's"));
            ImageMaker flux3 = p.open("flux3-klein").as(ImageMaker.class);
            model.caption = "a".repeat(Requests.MAX_IMAGE_PROMPT + 1);   // stops the call before the set loads
            assertThrows(PromptUpsampler.TooLongException.class,
                    () -> flux3.generate(ImageRequest.of("a fox").withSize(64, 64).withUpsample(true)));
            assertEquals(1, model.loads);
            assertEquals(List.of("the runtime's"), given);
        }
    }

    /** With a gate, an upsampler file rewritten after its decision and before it loads is refused, never loaded. */
    @Test
    void withAGateAnUpsamplerFileChangedBeforeItLoadsIsRefused() throws Exception {
        onDisk("flux3-klein");
        upsamplerOnDisk();
        var model = new StandIn();
        Path gguf = dir.resolve("models").resolve(ModelCatalog.require("flux3-klein").group(ModelCatalog.UPSAMPLER).parts()
                .stream().filter(x -> x.role().equals(ModelCatalog.UPSAMPLER_MODEL)).findFirst().orElseThrow().primary().repo())
                .resolve(upsamplerGguf());
        PromptUpsampler.Loader loader = new PromptUpsampler.Loader() {
            @Override public PromptUpsampler.Model load(Path g, Path mmproj) { return model.loader().load(g, mmproj); }

            @Override public long bytes(Path g, Path mmproj) {   // asked after the decision, before the load
                try { Files.writeString(gguf, "rewritten"); }
                catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                return 0;
            }
        };
        try (var p = provider(loader)) {
            runtime.gate((m, k) -> m.files().forEach(org.fornax4j.Resolved.File::sha256));
            ImageMaker flux3 = p.open("flux3-klein").as(ImageMaker.class);
            var e = assertThrows(org.fornax4j.GateRefusedException.class,
                    () -> flux3.generate(ImageRequest.of("a fox").withSize(64, 64).withUpsample(true)));
            assertTrue(e.getMessage().contains("changed"), e.getMessage());
            assertEquals(0, model.loads);
        }
    }

    /**
     * With a gate, a text encoder in place of the set's own is decided on before its header is read: refused, the
     * caller gets the refusal, not what the header would have said of its shape.
     */
    @Test
    void withAGateATextEncoderIsDecidedOnBeforeItsHeaderIsRead() throws Exception {
        flux2Klein("qwen3", 2560, 36);
        Path other = encoder(dir.resolve("big.gguf"), "qwen3", 4096, 36);
        Path refused = other.toRealPath();
        var image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        var request = ImageRequest.of("a kiln").withSize(64, 64).withTextEncoder(other.toString());
        try (var p = provider()) {
            runtime.gate((m, k) -> {
                if (m.files().stream().anyMatch(f -> f.onDisk().map(refused::equals).orElse(false)))
                    throw new org.fornax4j.GateRefusedException(m, k, "not that encoder");
            });
            ImageMaker m = p.open("flux2-klein").as(ImageMaker.class);
            assertThrows(org.fornax4j.GateRefusedException.class, () -> m.generate(request));
            assertThrows(org.fornax4j.GateRefusedException.class, () -> p.edit("flux2-klein", request, List.of(image)));
            assertTrue(runtime.pool().entries().isEmpty(), "nothing loaded");
        }
    }
}
