package org.liberationdata.fornax.api;

import java.util.Objects;

/**
 * What to draw ({@link ImageMaker#generate(ImageRequest)}): a prompt, the size, how many images, and Fornax's own
 * settings that a Fornax4j Server's {@code /v1/images/generations} takes too. {@link #of} gives the server's defaults:
 * 1024x1024, one image, and the model's own steps and guidance (its catalogue entry's), with a random seed.
 *
 * <p>The values are checked when it is drawn, before anything is sent or loaded, as a server checks them, so the two
 * refuse a request alike: see {@link ImageMaker#generate(ImageRequest)}.
 *
 * @param n        how many images, each with the next seed: from 1 to 8 (OpenAI's {@code n})
 * @param steps    denoising steps, from 1 to 100, or null for the model's own (20, or 8 for a distilled Turbo)
 * @param cfgScale how closely the image follows the prompt (0 or more, finite), or null for the model's own
 * @param seed     the first image's seed (0 or more), or null for a random one; the same seed, size and settings give
 *                 the same image
 * @param textEncoder another text encoder in place of the model's own, or null for its own: a path, or an
 *                 {@code org/name[@commit][:TAG]} reference, that must be on disk already (it is never downloaded for
 *                 this) and of the shape the model was trained with (a fine-tune of its own); see
 *                 {@link #withTextEncoder}
 */
public record ImageRequest(String prompt, int width, int height, int n, Integer steps, Double cfgScale, Long seed,
                           String textEncoder) {
    public ImageRequest {
        Objects.requireNonNull(prompt, "prompt");
    }

    /** With the model's own text encoder: the constructor of the releases before {@link #textEncoder} came. */
    public ImageRequest(String prompt, int width, int height, int n, Integer steps, Double cfgScale, Long seed) {
        this(prompt, width, height, n, steps, cfgScale, seed, null);
    }

    /** One 1024x1024 image of {@code prompt}, with the model's own steps and guidance and a random seed. */
    public static ImageRequest of(String prompt) { return new ImageRequest(prompt, 1024, 1024, 1, null, null, null); }

    /** In multiples of 16, from 64 to 4096 a side and at most 4 megapixels. */
    public ImageRequest withSize(int width, int height) {
        return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed, textEncoder);
    }

    public ImageRequest withN(int n) { return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed, textEncoder); }

    public ImageRequest withSteps(int steps) {
        return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed, textEncoder);
    }

    public ImageRequest withCfgScale(double cfgScale) {
        return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed, textEncoder);
    }

    public ImageRequest withSeed(long seed) {
        return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed, textEncoder);
    }

    /**
     * Drawn with another text encoder in place of the model's own (null for its own), as {@code fornax image
     * --text-encoder} draws: a fine-tune of the language model the image model was trained with, published as a GGUF
     * (or safetensors) file, which changes how a prompt is read. A path, or an {@code org/name[@commit][:TAG]}
     * reference, on disk already: one that isn't is refused as an unknown model, and nothing is downloaded for it,
     * whatever the server or the {@code Fornax} may download otherwise. Its header is checked against the model's own
     * encoder before anything loads: a file of another architecture, width or number of layers is refused, naming both.
     * The model loaded with it is another model in the pool from the one with its own, so the two are never mixed up.
     */
    public ImageRequest withTextEncoder(String textEncoder) {
        return new ImageRequest(prompt, width, height, n, steps, cfgScale, seed, textEncoder);
    }
}
