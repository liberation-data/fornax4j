package org.fornax4j.api;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * A model that edits the images it is given, as its prompt says ({@link Capability#IMAGE_EDIT}): an image set that
 * takes reference images (Qwen-Image-Edit, which needs one, and FLUX.2 [klein], which draws from a prompt alone too, as
 * an {@link ImageMaker}). Thread-safe; one image at a time per model, drawn or edited, so calls wait their turn.
 */
public interface ImageEditor extends Model {

    /** One image of {@code image} as the prompt says, at its size, with the model's own settings. */
    default Image edit(String prompt, Image image) {
        return edit(ImageEditRequest.of(prompt, List.of(image))).getFirst();
    }

    /**
     * The images asked for, in order of their seeds, each drawn with all of the request's images as its references.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for what {@link ImageMaker#generate} refuses
     *         (a size of 0 by 0 aside, the first image's), no images, one that isn't a PNG's bytes, more than 50 MB or
     *         more than 16 megapixels (4096x4096); and, before the model loads (by a server, once sent), for more
     *         images than the model takes
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with other than the {@code n} images asked
     *         for, or with one that isn't a PNG
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    List<Image> edit(ImageEditRequest request);

    /**
     * {@link #edit(ImageEditRequest)}, off the calling thread, as {@link ImageMaker#generateAsync} is: cancelling the
     * future stops the drawing in-process, at its next step; on a Fornax4j Server it hangs up, but the server draws on
     * (its reply isn't streamed, so it can't tell).
     */
    default CompletableFuture<List<Image>> editAsync(ImageEditRequest request) { return editAsync(request, p -> {}); }

    /**
     * {@link #editAsync(ImageEditRequest)}, telling {@code progress} how far it has got, as
     * {@link ImageMaker#generateAsync(ImageRequest, Consumer)} tells it.
     */
    CompletableFuture<List<Image>> editAsync(ImageEditRequest request, Consumer<Progress> progress);
}
