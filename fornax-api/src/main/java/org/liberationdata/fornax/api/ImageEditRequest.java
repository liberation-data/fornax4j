package org.liberationdata.fornax.api;

import java.util.List;
import java.util.Objects;

/**
 * What to make of the images given ({@link ImageEditor#edit(ImageEditRequest)}): a prompt saying what to change, the
 * images, and what a Fornax4j Server's {@code /v1/images/edits} takes besides, as {@link ImageRequest} has them.
 * {@link #of} gives the server's defaults: the first image's size (scaled down to at most 4 megapixels, in multiples of
 * 16), one image, and the model's own steps and guidance, with a random seed. Each image made is drawn with all of
 * {@code images} as its references; a model takes as many as it can (Qwen-Image-Edit one or more, FLUX.2 [klein] up to
 * its own limit), and refuses more.
 *
 * <p>The values are checked when it is sent, before anything is sent or loaded, as a server checks them, so the two
 * refuse a request alike: see {@link ImageEditor#edit(ImageEditRequest)}.
 *
 * @param images   the images to edit, as PNGs ({@link Image#of} reads one): at least one
 * @param width    the size of the images made, in multiples of 16 from 64 to 4096 a side and at most 4 megapixels; or
 *                 0, with {@code height} 0 too, for the first image's
 * @param n        how many images, each with the next seed: from 1 to 8
 * @param steps    denoising steps, from 1 to 100, or null for the model's own
 * @param cfgScale how closely the image follows the prompt (0 or more, finite), or null for the model's own
 * @param seed     the first image's seed (0 or more), or null for a random one
 * @param textEncoder another text encoder in place of the model's own, or null for its own, as
 *                 {@link ImageRequest#withTextEncoder} takes it
 * @param upsample whether the model's prompt upsampler rewrites the prompt first, around the images, as
 *                 {@link #withUpsample} says
 */
public record ImageEditRequest(String prompt, List<Image> images, int width, int height, int n, Integer steps,
                               Double cfgScale, Long seed, String textEncoder, boolean upsample) {
    public ImageEditRequest {
        Objects.requireNonNull(prompt, "prompt");
        images = List.copyOf(images);
    }

    /** Not upsampled: the constructor of the releases before {@link #upsample} came. */
    public ImageEditRequest(String prompt, List<Image> images, int width, int height, int n, Integer steps,
                            Double cfgScale, Long seed, String textEncoder) {
        this(prompt, images, width, height, n, steps, cfgScale, seed, textEncoder, false);
    }

    /** With the model's own text encoder: the constructor of the releases before {@link #textEncoder} came. */
    public ImageEditRequest(String prompt, List<Image> images, int width, int height, int n, Integer steps,
                            Double cfgScale, Long seed) {
        this(prompt, images, width, height, n, steps, cfgScale, seed, null, false);
    }

    /** One image of the images as the prompt says, at the first image's size, with the model's own settings. */
    public static ImageEditRequest of(String prompt, List<Image> images) {
        return new ImageEditRequest(prompt, images, 0, 0, 1, null, null, null);
    }

    /** In multiples of 16, from 64 to 4096 a side and at most 4 megapixels; 0 and 0 for the first image's. */
    public ImageEditRequest withSize(int width, int height) {
        return new ImageEditRequest(prompt, images, width, height, n, steps, cfgScale, seed, textEncoder, upsample);
    }

    public ImageEditRequest withN(int n) {
        return new ImageEditRequest(prompt, images, width, height, n, steps, cfgScale, seed, textEncoder, upsample);
    }

    public ImageEditRequest withSteps(int steps) {
        return new ImageEditRequest(prompt, images, width, height, n, steps, cfgScale, seed, textEncoder, upsample);
    }

    public ImageEditRequest withCfgScale(double cfgScale) {
        return new ImageEditRequest(prompt, images, width, height, n, steps, cfgScale, seed, textEncoder, upsample);
    }

    public ImageEditRequest withSeed(long seed) {
        return new ImageEditRequest(prompt, images, width, height, n, steps, cfgScale, seed, textEncoder, upsample);
    }

    /** Edited with another text encoder in place of the model's own, or null for its own ({@link ImageRequest#withTextEncoder}). */
    public ImageEditRequest withTextEncoder(String textEncoder) {
        return new ImageEditRequest(prompt, images, width, height, n, steps, cfgScale, seed, textEncoder, upsample);
    }

    /**
     * Edited from the prompt as the model's prompt upsampler rewrites it around the images (its edit instructions, with
     * the images as its references), as {@code fornax image --upsample --ref} does; otherwise as
     * {@link ImageRequest#withUpsample} says. The caption drawn is each image's {@link Image#revisedPrompt}.
     */
    public ImageEditRequest withUpsample(boolean upsample) {
        return new ImageEditRequest(prompt, images, width, height, n, steps, cfgScale, seed, textEncoder, upsample);
    }
}
