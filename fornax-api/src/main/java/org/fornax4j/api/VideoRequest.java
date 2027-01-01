package org.fornax4j.api;

import java.util.Objects;

/**
 * What clip to make ({@link VideoMaker#video(VideoRequest)}): a prompt, the size, how many frames at what rate, and the
 * settings a Fornax4j Server's {@code /v1/videos} takes besides. {@link #of} gives the defaults Fornax Studio's video
 * presets have: 672x448, 49 frames at 24 fps (about two seconds), the set's own steps and guidance, a random seed, no
 * first or end frame, and sound.
 *
 * <p>Each set runs its own recommended recipe. {@code ltx-2.5-distilled} drafts at this size, upscales the draft with
 * LTX's learned x2 upscaler and refines it, so its clip is <b>twice this size</b> (1344x896 by default);
 * {@code ltx-2.5-dev} renders one pass at this size. {@link Video#width()} and {@link Video#height()} say the clip's.
 *
 * <p>The values are checked when it is sent, before anything is loaded, as a server checks them, so the two refuse a
 * request alike: see {@link VideoMaker#video(VideoRequest)}.
 *
 * @param width    the draft's width: a multiple of 16, from 128 to 1536. LTX's sides are multiples of 32, so one that
 *                 isn't is rounded to one, halves up (144 is drafted at 160)
 * @param height   the draft's height: a multiple of 16, from 128 to 1536, rounded as the width is
 * @param frames   how many frames: 8n + 1, from 9 to 313 (LTX's latent packs 8 frames after the first), and width x
 *                 height x frames at most 1536 x 1536 x 49
 * @param fps      frames a second, from 1 to 60
 * @param steps    the sampling steps, from 1 to 100, or null for the set's own: dev's 20. The distilled set's two-stage
 *                 recipe has fixed sigmas, 8 steps to the draft and 3 to the refine, whatever this says
 * @param cfgScale how closely the clip follows the prompt (0 or more, finite), or null for the set's own (the distilled
 *                 set takes 1 alone, dev 3 by default)
 * @param seed     the seed (0 or more), or null for a random one; the same seed and request make the same clip
 * @param image    the first frame, as a PNG ({@link Image#of} reads one), or null for none: cropped about its centre to
 *                 the clip's shape and scaled to its size; each side at least 64, and the longer at most 2.4 times the
 *                 other
 * @param audio    whether the clip has sound. LTX makes sound and picture together, so the model runs as it was trained
 *                 either way, and without sound the track is left out of the mp4
 * @param endImage the end frame, the clip's last, as a PNG, or null for none: made the clip's as the first frame is, and
 *                 checked alike. With the first frame the same picture, the clip ends where it began, so it loops
 */
public record VideoRequest(String prompt, int width, int height, int frames, int fps, Integer steps, Double cfgScale,
                           Long seed, Image image, boolean audio, Image endImage) {
    /** The draft's size, frames and rate when a request doesn't say: Fornax Studio's video presets'. */
    public static final int WIDTH = 672, HEIGHT = 448, FRAMES = 49, FPS = 24;

    public VideoRequest {
        Objects.requireNonNull(prompt, "prompt");
    }

    /** Without an end frame: the constructor of the releases before {@link #endImage} came. */
    public VideoRequest(String prompt, int width, int height, int frames, int fps, Integer steps, Double cfgScale,
                        Long seed, Image image, boolean audio) {
        this(prompt, width, height, frames, fps, steps, cfgScale, seed, image, audio, null);
    }

    /** A clip of the prompt with sound: 672x448 drafted, 49 frames at 24 fps, the set's own steps and guidance, a random seed. */
    public static VideoRequest of(String prompt) {
        return new VideoRequest(prompt, WIDTH, HEIGHT, FRAMES, FPS, null, null, null, null, true, null);
    }

    /** The draft's size: multiples of 16 from 128 to 1536 a side. The distilled set's clip is twice it. */
    public VideoRequest withSize(int width, int height) {
        return new VideoRequest(prompt, width, height, frames, fps, steps, cfgScale, seed, image, audio, endImage);
    }

    /** 8n + 1 frames, from 9 to 313 (fewer at a large size: width x height x frames is at most 1536 x 1536 x 49). */
    public VideoRequest withFrames(int frames) {
        return new VideoRequest(prompt, width, height, frames, fps, steps, cfgScale, seed, image, audio, endImage);
    }

    public VideoRequest withFps(int fps) {
        return new VideoRequest(prompt, width, height, frames, fps, steps, cfgScale, seed, image, audio, endImage);
    }

    public VideoRequest withSteps(int steps) {
        return new VideoRequest(prompt, width, height, frames, fps, steps, cfgScale, seed, image, audio, endImage);
    }

    public VideoRequest withCfgScale(double cfgScale) {
        return new VideoRequest(prompt, width, height, frames, fps, steps, cfgScale, seed, image, audio, endImage);
    }

    public VideoRequest withSeed(long seed) {
        return new VideoRequest(prompt, width, height, frames, fps, steps, cfgScale, seed, image, audio, endImage);
    }

    /** The clip starts from this picture, a PNG ({@link Image#of} reads one). */
    public VideoRequest withImage(Image image) {
        return new VideoRequest(prompt, width, height, frames, fps, steps, cfgScale, seed, image, audio, endImage);
    }

    /**
     * The clip ends on this picture, a PNG ({@link Image#of} reads one), with a first frame or without. The same picture
     * as the first frame makes a loop.
     */
    public VideoRequest withEndImage(Image endImage) {
        return new VideoRequest(prompt, width, height, frames, fps, steps, cfgScale, seed, image, audio, endImage);
    }

    public VideoRequest withAudio(boolean audio) {
        return new VideoRequest(prompt, width, height, frames, fps, steps, cfgScale, seed, image, audio, endImage);
    }

    /** How long the clip runs, in seconds: frames over fps. */
    public double seconds() { return frames / (double) fps; }
}
