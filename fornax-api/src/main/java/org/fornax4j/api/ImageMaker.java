package org.fornax4j.api;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * A model that draws images from a prompt ({@link Capability#IMAGE}). Thread-safe; one image at a time per model, so
 * calls wait their turn. A model that edits an image it is given (Qwen-Image-Edit) needs one, so it hasn't this trait.
 */
public interface ImageMaker extends Model {

    /** One 1024x1024 image of the prompt, with the model's own settings ({@link ImageRequest#of}). */
    default Image generate(String prompt) { return generate(ImageRequest.of(prompt)).getFirst(); }

    /**
     * The images asked for, in order of their seeds.
     *
     * @throws IllegalArgumentException before anything is sent or loaded, for a blank prompt, one with a NUL in it or
     *         one of more than 4000 characters (as OpenAI's), a size that isn't in multiples of 16 from 64 to 4096 a
     *         side or is past 4 megapixels, {@code n} outside 1 to 8, steps outside 1 to 100, a negative, NaN or
     *         infinite cfg scale, or a negative seed; and, before the model loads (by a server, once sent), for a
     *         prompt that names a file ({@code <image:PATH>}, {@code <embedding:PATH>}), which the engine would open
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     * @throws ServerRefusedException from a Fornax4j Server that refuses the key (a 401 or 403): not tried again
     * @throws ServerFailedException from a Fornax4j Server that fails the request otherwise, its words its own
     * @throws UnexpectedReplyException from a Fornax4j Server that answers with other than the {@code n} images asked
     *         for (fewer or more: what came isn't the answer, so none of it is handed back), or with one that isn't a PNG
     * @throws ServerUnreachableException for a Fornax4j Server that can't be reached, or is lost during the call
     */
    List<Image> generate(ImageRequest request);

    /**
     * {@link #generate(ImageRequest)}, off the calling thread: an image takes seconds on a GPU and minutes on a CPU. The
     * future fails as {@link #generate} does, with the exception itself rather than a wrapper.
     *
     * <p>Cancelling the future stops the drawing at its next step, in-process or on a Fornax4j Server: from a server the
     * reply is streamed, and hanging up stops it. A server too old to stream images answers whole, and goes on drawing
     * the image under way (and the others asked for) until it is done, as it can't tell that its client has gone.
     */
    default CompletableFuture<List<Image>> generateAsync(ImageRequest request) { return generateAsync(request, p -> {}); }

    /**
     * {@link #generateAsync(ImageRequest)}, telling {@code progress} how far it has got: while it waits its turn for the
     * model, as it loads the model (if it has to), as the model rewrites the prompt ({@link ImageRequest#upsample}), and
     * after each sampling step, counted across every image asked for ({@link Progress#total}: the images times the
     * steps; 0 while the steps aren't known). From a Fornax4j Server it is told what the server tells, streamed; a server
     * too old to stream images tells nothing. Take each as where the drawing is now, not as one call per step: a step
     * may go untold. {@code progress} is called on a thread of Fornax4j's, not the caller's, so it should return
     * quickly; an exception it throws fails the call. A request refused up front is thrown here, before a future is
     * made.
     */
    CompletableFuture<List<Image>> generateAsync(ImageRequest request, Consumer<Progress> progress);
}
