package org.fornax4j.sd;

import org.fornax4j.GreyLevels;
import org.fornax4j.LocalRuntime;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.UnknownModelException;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.TextEncoders;

import javax.imageio.ImageIO;
import java.awt.Dimension;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Drawing an image from a prompt with a catalogue image set, as Fornax4j Server's {@code /v1/images/generations} and
 * fornax-api's in-process {@link org.fornax4j.api.ImageMaker} ({@link DiffusionProvider}) both do it: the
 * same files loaded, the same settings where a request leaves them out, the same seeds and the same PNG bytes, so an
 * image made in-process is the one a server sends for the same request. Editing images ({@code /v1/images/edits},
 * through {@link org.fornax4j.sd.internal.ImageEdits}) too: which sets edit, how many images each takes,
 * and the size of an edit that names none.
 *
 * <p>Internal to Fornax's own modules (the server and this one's provider); it may change in any release.
 */
public final class ImageGeneration {
    private ImageGeneration() {}

    /** A catalogue image set's model: its diffusion model, VAE and text encoder ({@code llm}). */
    public static DiffusionModel load(Found f) {
        return new DiffusionModel(DiffusionModel.Config.builder().diffusionModel(f.file("diffusion_model").toString())
                .vae(f.file("vae").toString()).llm(f.file("llm").toString()).build());
    }

    /**
     * The text encoder a request names in place of an image set's own ({@code text_encoder}, fornax-api's
     * {@code ImageRequest.withTextEncoder}), if it is on disk already ({@link TextEncoders#onDisk}): it is never
     * downloaded for a request, whatever the server or the {@code Fornax} may download otherwise, as the request's
     * model is what its caller allowed to be fetched, not every file it may name. Looked up before the set is found,
     * so a name that names nothing here downloads nothing at all.
     *
     * @throws UnknownModelException    for a name that is no file and nothing the cache has
     * @throws IllegalArgumentException for a catalogue model's alias that is no language model
     */
    public static Path textEncoder(String name, FornaxHub hub) {
        return TextEncoders.onDisk(name, hub).orElseThrow(() -> noTextEncoder(name, "a file by its path, or "));
    }

    /**
     * {@link #textEncoder(String, FornaxHub)} by an {@code org/name[@commit][:TAG]} reference or a chat model's alias
     * alone, never a path ({@link TextEncoders#cached}): what a server takes from a client, whose request mustn't learn
     * which files the server's machine has.
     *
     * @throws UnknownModelException    for a name that the cache hasn't
     * @throws IllegalArgumentException for a catalogue model's alias that is no language model
     */
    public static Path cachedTextEncoder(String name, FornaxHub hub) {
        return TextEncoders.cached(name, hub).orElseThrow(() -> noTextEncoder(name, ""));
    }

    private static UnknownModelException noTextEncoder(String name, String path) {
        return new UnknownModelException("no text encoder " + name + " on disk here: a text encoder is " + path + "an "
                + "org/name:TAG reference or a chat model's alias already downloaded (fornax pull), and a request's text "
                + "encoder is never downloaded");
    }

    /**
     * The set found for a call ({@code f}, with its files) with {@code encoder} in place of its own text encoder
     * ({@code llm}), as {@code runtime} puts it there ({@link LocalRuntime#withFile}: decided on first, where a
     * {@link org.fornax4j.Gate} decides on models, before its header is read), once {@link TextEncoders#refusal} finds
     * it of the shape the set was trained with: another model in the pool from the set with its own, and the same one
     * for every request with that file. Read from the headers alone, before anything loads.
     *
     * @throws IllegalArgumentException for a file that is no text encoder Fornax4j can read, or one of another shape,
     *                                  naming both shapes, as {@code fornax image --text-encoder} refuses it
     * @throws org.fornax4j.GateRefusedException as the gate refuses the file
     */
    public static Found withTextEncoder(LocalRuntime runtime, Found f, Path encoder) {
        Found with = runtime.withFile(f, "llm", encoder);
        var why = TextEncoders.refusal(f.set() != null ? f.set().id() : f.id(), f.file("llm"), encoder);
        if (why.isPresent()) throw new IllegalArgumentException(why.get());
        return with;
    }

    /**
     * The engine's requests for {@code n} images of the prompt, the i-th with seed {@code seed + i}: steps and cfg null
     * take the set's own ({@link ModelCatalog#imageSteps}, {@link ModelCatalog#imageCfg}). Built before the model is
     * loaded, so a prompt the engine refuses fails first.
     *
     * @throws IllegalArgumentException for a prompt that names a file ({@code <image:PATH>}), which the engine would open
     */
    public static List<DiffusionModel.Request> requests(ModelSet set, String prompt, int width, int height, Integer steps,
                                                        Double cfg, long seed, int n) {
        double c = cfg != null ? cfg : ModelCatalog.imageCfg(set);
        int s = steps != null ? steps : ModelCatalog.imageSteps(set);
        List<DiffusionModel.Request> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(new DiffusionModel.Request(prompt, width, height, s, c, seed + i));
        return out;
    }

    // ---- edits ----

    /**
     * Refuses a set that edits no image ({@link ModelCatalog#takesRefImages}): it draws from the prompt alone, and would
     * silently drop the images. The message names the sets that do edit.
     *
     * @throws IllegalArgumentException for such a set
     */
    public static void checkEdits(ModelSet set) {
        if (ModelCatalog.takesRefImages(set)) return;
        List<String> editing = ModelCatalog.of(Kind.IMAGE).stream().filter(ModelCatalog::takesRefImages).map(ModelSet::id)
                .toList();
        throw new IllegalArgumentException(set.id() + " draws from a prompt alone and edits no image; the image sets that "
                + "edit are " + String.join(", ", editing));
    }

    /**
     * Refuses no reference images, or more than the set takes ({@link ModelCatalog#maxRefImages}).
     *
     * @throws IllegalArgumentException for {@code count} outside 1 to the set's most
     */
    public static void checkRefImages(ModelSet set, int count) {
        if (count < 1) throw new IllegalArgumentException(set.id() + " edits an image: give it at least one");
        int most = ModelCatalog.maxRefImages(set);
        if (count > most)
            throw new IllegalArgumentException(set.id() + " takes at most " + most + " reference image"
                    + (most == 1 ? "" : "s") + ", not " + count);
    }

    /**
     * The size of an edit that names none: the first reference image's, scaled down (keeping its shape) to at most
     * {@link Requests#MAX_IMAGE_PIXELS}, each side rounded down to a multiple of 16 (the models' patch) and kept within
     * 64 to 4096, so that it is a size {@link Requests#imageSize} takes.
     */
    public static Dimension sizeFor(int width, int height) {
        double scale = Math.min(1, Math.sqrt((double) Requests.MAX_IMAGE_PIXELS / ((double) width * height)));
        return new Dimension(side(width * scale), side(height * scale));
    }

    private static int side(double side) { return Math.clamp((long) side / 16 * 16, 64, 4096); }

    /**
     * A reference image as the engine gets it: scaled down (keeping its shape) to at most
     * {@link Requests#MAX_IMAGE_PIXELS} when it is larger, as the engine encodes each reference whole, at every step, and
     * the models make nothing larger. An image with alpha has it dropped first, as the engine's input drops it for one
     * not scaled ({@code GreyLevels.rgb}): drawn as it is, a transparent pixel would be blended to black.
     */
    public static BufferedImage reference(BufferedImage image) {
        long pixels = (long) image.getWidth() * image.getHeight();
        if (pixels <= Requests.MAX_IMAGE_PIXELS) return image;
        double scale = Math.sqrt((double) Requests.MAX_IMAGE_PIXELS / pixels);
        int w = Math.max(1, (int) (image.getWidth() * scale)), h = Math.max(1, (int) (image.getHeight() * scale));
        // a side kept at 1 pixel scales by less than the image: the other keeps it within the limit
        if ((long) w * h > Requests.MAX_IMAGE_PIXELS) {
            if (w == 1) h = Requests.MAX_IMAGE_PIXELS;
            else w = Requests.MAX_IMAGE_PIXELS;
        }
        BufferedImage source = image.getColorModel().hasAlpha() ? opaque(image) : image;
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(source, 0, 0, w, h, null);
        } finally { g.dispose(); }
        return out;
    }

    /** The image's colours with its alpha dropped, row by row, as {@code GreyLevels.rgb} takes them: grey as stored. */
    private static BufferedImage opaque(BufferedImage image) {
        int w = image.getWidth(), h = image.getHeight();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        byte[] levels = GreyLevels.of(image);
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            if (levels == null) image.getRGB(0, y, w, 1, row, 0, w);
            else for (int x = 0; x < w; x++) row[x] = (levels[y * w + x] & 0xff) * 0x010101;
            out.setRGB(0, y, w, 1, row, 0, w);
        }
        return out;
    }

    /** A seed for a request that names none: a random one, of the size every engine takes. */
    public static long randomSeed() { return ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE); }

    /** The image as a PNG file's bytes: what a server's {@code b64_json} carries. */
    public static byte[] png(BufferedImage image) {
        var out = new ByteArrayOutputStream();
        try { ImageIO.write(image, "png", out); } catch (IOException e) { throw new UncheckedIOException(e); }
        return out.toByteArray();
    }
}
