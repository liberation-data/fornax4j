package org.fornax4j.sd;

import org.fornax4j.InProcessProvider;
import org.fornax4j.LocalRuntime;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.ModelPool;
import org.fornax4j.api.Capability;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageEditRequest;
import org.fornax4j.api.ImageEditor;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.Model;
import org.fornax4j.api.Progress;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.sd.internal.ImageEdits;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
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
 * pool ({@link ImageGeneration#withTextEncoder}). A request may ask for its prompt to be upsampled
 * ({@link ImageRequest#upsample}): the set's prompt upsampler ({@link PromptUpsampler}), on disk already and never
 * downloaded for it, is loaded once the set is found, asked, and freed before the set is leased, the pool's budget held
 * for it meanwhile; each image drawn from its caption carries it ({@link Image#revisedPrompt}).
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

    /** The pace each image set has kept in this process, from which a call's time left is estimated. */
    private final Pace pace = new Pace();

    /** What loads a request's prompt upsampler: llama.cpp's vision chat, but a test's stand-in. */
    private final PromptUpsampler.Loader upsamplers;

    DiffusionProvider(Shared shared) { this(shared, PromptUpsampler.LLAMA); }

    /** With the prompt upsampler loaded by {@code upsamplers}: {@link PromptUpsampler#LLAMA}, but in tests. */
    DiffusionProvider(Shared shared, PromptUpsampler.Loader upsamplers) {
        super(shared, EnumSet.of(Capability.IMAGE, Capability.IMAGE_EDIT));
        this.upsamplers = upsamplers;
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
        Upsampling up = upsampling(model, request, images, editRequests(model, request, images));
        return call(model, Capability.IMAGE, loaded(request, up), (DiffusionModel m) -> draw(m, up));
    }

    /** Checked as {@link #edit(String, ImageRequest, List)} checks it, before a future is made. */
    @Override public CompletableFuture<List<Image>> editAsync(String model, ImageRequest request,
                                                              List<BufferedImage> images, Consumer<Progress> progress) {
        Objects.requireNonNull(progress, "progress");
        return drawAsync(model, request, upsampling(model, request, images, editRequests(model, request, images)), progress);
    }

    /** The set as a request loads it ({@link #encoder}), its prompt upsampled first once it is found if it asks. */
    private UnaryOperator<Found> loaded(ImageRequest request, Upsampling up) { return loaded(request, up, () -> {}); }

    /** {@link #loaded(ImageRequest, Upsampling)}, running {@code upsampling} as the upsampling begins, if it does. */
    private UnaryOperator<Found> loaded(ImageRequest request, Upsampling up, Runnable upsampling) {
        UnaryOperator<Found> encoder = encoder(request);
        return f -> up.upsampled(encoder.apply(f), upsampling);
    }

    /**
     * A request's prompt upsampling ({@link ImageRequest#upsample}), or none ({@link Upsampling#upsampled} then gives
     * the set as it is): the set's upsampler found on disk now ({@link PromptUpsampler#files}: an
     * {@code IllegalArgumentException} for a set without one, an {@code UnknownModelException} for one not all
     * downloaded, before the set is found or downloaded, and nothing downloaded for it), and run once the set is found
     * ({@link Upsampling#upsampled}, the call's {@code as}), before it is leased: so that a set that can't be had wastes
     * no upsampling, and the upsampler is freed before the set is leased (its memory is held from the pool's budget while it
     * runs, beside a set already loaded). A call runs its {@code as} and then its work on
     * one thread, so the caption the work reads is the one written.
     */
    private Upsampling upsampling(String id, ImageRequest request, List<BufferedImage> references,
                                  List<DiffusionModel.Request> requests) {
        if (!request.upsample()) return new Upsampling(id, null, null, List.of(), requests);
        return new Upsampling(id, PromptUpsampler.files(id, runtime().settings().hub()), request.prompt(), references,
                requests);
    }

    /**
     * One request's engine requests, checked, and their upsampling: the upsampler's files (null: not asked for), the
     * request's prompt and references, and once written, the caption and the engine requests drawn from it.
     */
    private final class Upsampling {
        private final String id, prompt;
        private final Map<String, Path> files;
        private final List<BufferedImage> references;
        private final List<DiffusionModel.Request> requests;
        private volatile String caption;
        private volatile List<DiffusionModel.Request> drawn;

        Upsampling(String id, Map<String, Path> files, String prompt, List<BufferedImage> references,
                   List<DiffusionModel.Request> requests) {
            this.id = id;
            this.files = files;
            this.prompt = prompt;
            this.references = references;
            this.requests = requests;
        }

        /**
         * The set found, as it is, once the upsampler has written the caption ({@code starting} run first): loaded,
         * asked and freed here, holding the pool's budget for its memory meanwhile ({@link #hold}: idle models unloaded
         * to make room, as for a load), so that it never shares memory the pool doesn't know of, and the floor until it
         * has loaded (#1428). A caption longer than an image prompt may be fails the call
         * ({@link PromptUpsampler#drawable}), as one the model left empty does: the model's answer, not the request, is
         * at fault. The engine requests are made with it here too, before the set is leased, so that
         * one the engine would refuse (a caption naming a file) is refused before the set loads.
         *
         * @throws IllegalStateException        for an empty or too long caption, or system prompts not the model's
         * @throws java.io.UncheckedIOException for its files failing to read
         */
        Found upsampled(Found f, Runnable starting) {
            if (files == null) return f;
            checkOpen();
            // decided on as files run beside the set, where a gate decides on models, before any is read; and each
            // checked to be the file decided on just before the upsampler loads
            LocalRuntime.Beside upsampler = runtime().groupForCall(id, ModelCatalog.UPSAMPLER, files);
            PromptUpsampler.Loader checked = new PromptUpsampler.Loader() {
                @Override public PromptUpsampler.Model load(Path gguf, Path mmproj) {
                    upsampler.check().run();
                    return upsamplers.load(gguf, mmproj, workerOptions());   // its worker the runtime's (#1273)
                }

                @Override public long bytes(Path gguf, Path mmproj) { return upsamplers.bytes(gguf, mmproj); }
            };
            starting.run();
            long bytes = PromptUpsampler.bytes(upsampler.files(), upsamplers);
            String c;
            // the hold counts against the floor until the upsampler has loaded, its memory taken then (#1428)
            try (ModelPool.Hold held = hold(id, Capability.IMAGE, "upsampling its prompt", bytes)) {
                c = PromptUpsampler.drawable(PromptUpsampler.upsample(upsampler.files(), prompt, references,
                        checked.allocating(held)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            drawn = requests.stream().map(r -> r.withPrompt(c)).toList();
            caption = c;
            return f;
        }

        /** The engine's requests: drawn from the caption where there is one. */
        List<DiffusionModel.Request> requests() {
            List<DiffusionModel.Request> d = drawn;
            return d == null ? requests : d;
        }

        /** The images, each with the caption it was drawn from where there is one. */
        List<Image> revised(List<Image> images) {
            String c = caption;
            return c == null ? images : images.stream().map(i -> i.withRevisedPrompt(c)).toList();
        }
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
        return f -> ImageGeneration.withTextEncoder(runtime(), f, encoder);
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
    private List<Image> draw(DiffusionModel m, Upsampling up) {
        List<Image> out = new ArrayList<>();
        for (var r : up.requests()) {
            checkOpen();
            out.addAll(images(m.generate(r)));
        }
        return up.revised(out);
    }

    private static List<Image> images(List<BufferedImage> drawn) {
        List<Image> out = new ArrayList<>();
        for (BufferedImage b : drawn) out.add(new Image(ImageGeneration.png(b), b.getWidth(), b.getHeight()));
        return out;
    }

    /**
     * The images, one after another, as PNGs, off the calling thread: each image is the engine's own future, which
     * cancelling the returned one cancels: the run stops at its next step, or never starts if it is still waiting for the
     * model's thread; the images not yet begun aren't. {@code progress} is told as {@link ImageProgress} counts.
     */
    private CompletableFuture<List<Image>> drawAsync(String id, ImageRequest request, Upsampling up,
                                                     Consumer<Progress> progress) {
        ImageProgress told = new ImageProgress(up.requests(), id, pace, progress);
        LoadListener loads = new LoadListener() {
            @Override public void waiting() { told.waiting(); }

            @Override public void loading() { told.loading(); }

            @Override public void loaded(java.time.Duration took) {}
        };
        return callAsync(id, Capability.IMAGE, loaded(request, up, told::upsampling), loads, (DiffusionModel m,
                                                                      CompletableFuture<List<Image>> out) -> {
            List<Image> images = new ArrayList<>();
            List<DiffusionModel.Request> requests = up.requests();
            for (int i = 0; i < requests.size(); i++) {
                if (out.isDone()) throw new CancellationException("cancelled");
                checkOpen();   // closed between images: close() stopped only the one under way
                CompletableFuture<List<BufferedImage>> engine = m.generateAsync(requests.get(i), told.image(i));
                out.whenComplete((x, e) -> { if (out.isCancelled()) engine.cancel(true); });
                try { images.addAll(images(engine.join())); }
                catch (CompletionException e) {
                    if (e.getCause() instanceof RuntimeException re) throw re;
                    throw e;
                }
            }
            return up.revised(images);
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
            Upsampling up = upsampling(id(), request, List.of(), requests(id(), request));
            return call(id(), Capability.IMAGE, loaded(request, up), (DiffusionModel m) -> draw(m, up));
        }

        /**
         * Cancelling the future stops the drawing ({@link #drawAsync}); an upsampling under way runs to its end, but
         * nothing is drawn after it.
         */
        @Override public CompletableFuture<List<Image>> generateAsync(ImageRequest request, Consumer<Progress> progress) {
            need(Capability.IMAGE);
            Objects.requireNonNull(progress, "progress");
            return drawAsync(id(), request, upsampling(id(), request, List.of(), requests(id(), request)), progress);
        }

        @Override public List<Image> edit(ImageEditRequest request) {
            need(Capability.IMAGE_EDIT);
            return DiffusionProvider.this.edit(id(), request);
        }

        /** Checked and decoded as {@link #edit(ImageEditRequest)} is; cancelling the future stops the drawing. */
        @Override public CompletableFuture<List<Image>> editAsync(ImageEditRequest request, Consumer<Progress> progress) {
            need(Capability.IMAGE_EDIT);
            Objects.requireNonNull(progress, "progress");
            Requests.imageEdit(request);
            List<BufferedImage> images = ImageEdits.decode(request.images());
            return DiffusionProvider.this.editAsync(id(), ImageEdits.request(request, images), images, progress);
        }
    }
}
