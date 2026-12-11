package org.liberationdata.fornax.sd;

import org.liberationdata.fornax.InProcessProvider;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.ImageEditRequest;
import org.liberationdata.fornax.api.ImageEditor;
import org.liberationdata.fornax.api.ImageMaker;
import org.liberationdata.fornax.api.ImageRequest;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.sd.internal.ImageEdits;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.UnaryOperator;

/**
 * fornax-api's images in-process, through stable-diffusion.cpp: with fornax-sd on the classpath, {@code Fornax.open()}
 * runs a catalogue image set ({@code flux2-klein}, {@code z-image-turbo}, ...) as an {@link ImageMaker}. Sets load, and
 * requests are drawn, as Fornax4j Server does it ({@link ImageGeneration}), so the two give the same PNGs; a set that
 * needs an image to edit (Qwen-Image-Edit) has no {@link Capability#IMAGE} trait here or there, only
 * {@link Capability#IMAGE_EDIT}: an {@link ImageEditor}, as FLUX.2 [klein] is too. Fornax4j Server edits through this
 * provider ({@link ImageEdits}), in the same pool ({@link InProcessProvider} has the rest: names, downloads, the pool,
 * closing). A request may name another text encoder in place of a set's own ({@link ImageRequest#textEncoder}): one on
 * disk already, never downloaded for it, of the set's own encoder's shape; the set loaded with it is another model in the
 * pool ({@link ImageGeneration#withTextEncoder}).
 *
 * <p>Public only for {@link java.util.ServiceLoader}, which finds its {@link Factory}; use it through {@code Fornax}.
 */
public final class DiffusionProvider extends InProcessProvider implements ImageEdits {

    /** Makes the provider for a {@code Fornax}: registered in {@code META-INF/services}. */
    public static final class Factory implements LocalProvider.Factory {
        /** For {@link java.util.ServiceLoader}. */
        public Factory() {}

        @Override public LocalProvider create(FornaxConfig config, Shared shared) {
            return new DiffusionProvider(shared);
        }
    }

    DiffusionProvider(Shared shared) {
        super(shared, EnumSet.of(Capability.IMAGE, Capability.IMAGE_EDIT));
    }

    @Override protected Model model(String id, Set<Capability> traits) { return new Handle(id, traits); }

    @Override protected AutoCloseable load(Found f) { return ImageGeneration.load(f); }

    @Override protected void stop(AutoCloseable model) { ((DiffusionModel) model).cancel(); }

    /**
     * The engine's requests for a request checked as a server checks it ({@link Requests#image}), with the set's own
     * steps and guidance where it leaves them out and a random seed where it names none, as a server picks one.
     */
    static List<DiffusionModel.Request> requests(String id, ImageRequest r) {
        Requests.image(r);
        long seed = r.seed() != null ? r.seed() : ImageGeneration.randomSeed();
        return ImageGeneration.requests(ModelCatalog.require(id), r.prompt(), r.width(), r.height(), r.steps(), r.cfgScale(),
                seed, r.n());
    }

    /**
     * Each image drawn with all of {@code images} as its references, scaled down where larger than an image the set
     * makes ({@link ImageGeneration#reference}). The request is checked first, as a draw's ({@link #requests}: its
     * prompt's length by {@link Requests#imagePrompt} and the engine's {@code DiffusionModel.Request}), before the set
     * is looked at; then the set, and how many images it takes; all before anything loads. As an image request, leased
     * under {@link Capability#IMAGE}: one model loaded draws and edits alike.
     */
    @Override public List<Image> edit(String model, ImageRequest request, List<BufferedImage> images) {
        List<DiffusionModel.Request> requests = editRequests(model, request, images);
        return call(model, Capability.IMAGE, encoder(request), (DiffusionModel m) -> draw(m, requests));
    }

    /**
     * The set as a request loads it: with its own text encoder, or with the one it names in its place
     * ({@link ImageRequest#textEncoder}), looked up on disk now ({@link ImageGeneration#textEncoder}: one that isn't is
     * an {@code UnknownModelException}, before the set is found or downloaded) and checked against the set's own once
     * the set is found ({@link ImageGeneration#withTextEncoder}), before anything loads: the set with it is another
     * model in the pool, by its key.
     */
    private UnaryOperator<Found> encoder(ImageRequest request) {
        if (request.textEncoder() == null) return UnaryOperator.identity();
        Path encoder = ImageGeneration.textEncoder(request.textEncoder(), runtime().settings().hub());
        return f -> ImageGeneration.withTextEncoder(f, encoder);
    }

    /** {@link #edit}'s requests, checked as it says, before anything loads. */
    private static List<DiffusionModel.Request> editRequests(String model, ImageRequest request,
                                                             List<BufferedImage> images) {
        List<DiffusionModel.Request> drawn = requests(model, request);
        ModelSet set = ModelCatalog.require(model);   // a catalogue set: requests() refused any other name
        ImageGeneration.checkEdits(set);
        ImageGeneration.checkRefImages(set, images.size());
        List<BufferedImage> refs = images.stream().map(ImageGeneration::reference).toList();
        return drawn.stream().map(r -> r.withRefImages(refs)).toList();
    }

    /** The images, one after another, as PNGs; refused between them once closed: close() stops only the one running. */
    private List<Image> draw(DiffusionModel m, List<DiffusionModel.Request> requests) {
        List<Image> out = new ArrayList<>();
        for (var r : requests) {
            checkOpen();
            out.addAll(images(m.generate(r)));
        }
        return out;
    }

    private static List<Image> images(List<BufferedImage> drawn) {
        List<Image> out = new ArrayList<>();
        for (BufferedImage b : drawn) out.add(new Image(ImageGeneration.png(b), b.getWidth(), b.getHeight()));
        return out;
    }

    /**
     * The images, one after another, as PNGs, off the calling thread: each image is the engine's own future, which
     * cancelling the returned one cancels: the run stops at its next step, or never starts if it is still waiting for the
     * model's thread; the images not yet begun aren't.
     */
    private CompletableFuture<List<Image>> drawAsync(String id, UnaryOperator<Found> as,
                                                     List<DiffusionModel.Request> requests) {
        return callAsync(id, Capability.IMAGE, as, (DiffusionModel m, CompletableFuture<List<Image>> out) -> {
            List<Image> images = new ArrayList<>();
            for (var r : requests) {
                if (out.isDone()) throw new CancellationException("cancelled");
                checkOpen();   // closed between images: close() stopped only the one under way
                CompletableFuture<List<BufferedImage>> engine = m.generateAsync(r);
                out.whenComplete((x, e) -> { if (out.isCancelled()) engine.cancel(true); });
                try { images.addAll(images(engine.join())); }
                catch (CompletionException e) {
                    if (e.getCause() instanceof RuntimeException re) throw re;
                    throw e;
                }
            }
            return images;
        });
    }

    /**
     * A catalogue image set as an {@link ImageMaker} and an {@link ImageEditor}: its traits say whether it may be used as
     * each.
     */
    final class Handle extends InProcessProvider.Handle implements ImageMaker, ImageEditor {
        Handle(String id, Set<Capability> traits) { super(id, traits); }

        @Override public List<Image> generate(ImageRequest request) {
            need(Capability.IMAGE);
            List<DiffusionModel.Request> requests = requests(id(), request);
            return call(id(), Capability.IMAGE, encoder(request), (DiffusionModel m) -> draw(m, requests));
        }

        /** Cancelling the future stops the drawing ({@link #drawAsync}). */
        @Override public CompletableFuture<List<Image>> generateAsync(ImageRequest request) {
            need(Capability.IMAGE);
            List<DiffusionModel.Request> requests = requests(id(), request);
            return drawAsync(id(), encoder(request), requests);
        }

        @Override public List<Image> edit(ImageEditRequest request) {
            need(Capability.IMAGE_EDIT);
            return DiffusionProvider.this.edit(id(), request);
        }

        /** Checked and decoded as {@link #edit(ImageEditRequest)} is; cancelling the future stops the drawing. */
        @Override public CompletableFuture<List<Image>> editAsync(ImageEditRequest request) {
            need(Capability.IMAGE_EDIT);
            Requests.imageEdit(request);
            List<BufferedImage> images = ImageEdits.decode(request.images());
            ImageRequest drawn = ImageEdits.request(request, images);
            List<DiffusionModel.Request> requests = editRequests(id(), drawn, images);
            return drawAsync(id(), encoder(drawn), requests);
        }
    }
}
