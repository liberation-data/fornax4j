package org.liberationdata.fornax.sd.internal;

import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.ImageEditRequest;
import org.liberationdata.fornax.api.ImageRequest;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.sd.ImageGeneration;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Images edited by fornax-sd's in-process provider ({@link org.liberationdata.fornax.sd.DiffusionProvider}), for
 * Fornax4j Server's {@code POST /v1/images/edits}, on that provider's pool and {@code close()}: the server reaches every
 * engine through a provider, so that its models load, unload and are pinned as every route's are; and fornax-api's
 * {@link org.liberationdata.fornax.api.ImageEditor} in-process, through {@link #edit(String, ImageEditRequest)}.
 *
 * <p>Here rather than in fornax-api or fornax-core, which can't name {@link BufferedImage}: fornax-api needs no
 * {@code java.desktop}, and the images are decoded before they reach the engine.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the server is another module.
 * Don't build on it: it may change or go in any release. Applications edit with fornax-api's {@code ImageEditor}, or
 * with {@link org.liberationdata.fornax.sd.DiffusionModel}'s {@code Request.withRefImages}.
 */
public interface ImageEdits {

    /**
     * The images the catalogue image set by this name makes of {@code images} as the request's prompt says, in order of
     * their seeds: each image drawn with all of them as its reference images, at the request's size. A reference larger
     * than an image the set makes ({@link org.liberationdata.fornax.api.internal.Requests#MAX_IMAGE_PIXELS}) is scaled
     * down first, keeping its shape. A request that asks to be upsampled ({@link ImageRequest#upsample}) is drawn from
     * the caption the set's prompt upsampler writes of its prompt and the images, which each image made carries
     * ({@link Image#revisedPrompt}), as fornax-api's {@code ImageEditor} has it in-process.
     *
     * @throws IllegalArgumentException as {@link org.liberationdata.fornax.api.ImageMaker#generate} throws for the
     *                                  request, and before anything is loaded for a name no catalogue set has
     *                                  ({@link org.liberationdata.fornax.hub.ModelCatalog#require}), a set that edits
     *                                  nothing, no images, or more than the set takes
     *                                  ({@link org.liberationdata.fornax.hub.ModelCatalog#maxRefImages}); and as the
     *                                  provider's calls throw: {@code ModelRefusedException} for a set the lookup
     *                                  refuses, {@code UnknownModelException} for one it doesn't serve (one not
     *                                  downloaded, where it may not download)
     * @throws IllegalStateException    "this Fornax is closed", once the provider is closed or it cut the call off
     */
    List<Image> edit(String model, ImageRequest request, List<BufferedImage> images);

    /**
     * fornax-api's edit in-process: the request checked as a server checks it ({@link Requests#imageEdit}), its PNGs
     * decoded ({@link #decode}) and its size the first image's where it names none ({@link #request}), then
     * {@link #edit(String, ImageRequest, List)}'s.
     *
     * @throws IllegalArgumentException as {@link Requests#imageEdit}, {@link #decode} and
     *                                  {@link #edit(String, ImageRequest, List)} throw
     */
    default List<Image> edit(String model, ImageEditRequest request) {
        Requests.imageEdit(request);
        List<BufferedImage> images = decode(request.images());
        return edit(model, request(request, images), images);
    }

    /**
     * The images to edit, decoded, as a server decodes the files it is sent.
     *
     * @throws IllegalArgumentException for a PNG whose header reads but whose image doesn't decode
     */
    static List<BufferedImage> decode(List<Image> images) {
        List<BufferedImage> out = new ArrayList<>();
        for (Image i : images) {
            BufferedImage b;
            try { b = ImageIO.read(new ByteArrayInputStream(i.png())); }
            catch (IOException | RuntimeException e) {
                throw new IllegalArgumentException("image isn't a PNG that can be read (" + e.getMessage() + ")", e);
            }
            if (b == null) throw new IllegalArgumentException("image isn't a PNG that can be read");
            out.add(b);
        }
        return out;
    }

    /**
     * The edit as a draw's request: its size the first image's where it names none ({@link ImageGeneration#sizeFor}),
     * as a server's {@code size} of {@code auto} is; its text encoder, if it names one, and whether it is upsampled, as
     * they are.
     */
    static ImageRequest request(ImageEditRequest r, List<BufferedImage> images) {
        int w = r.width(), h = r.height();
        if (w == 0 && h == 0) {
            var auto = ImageGeneration.sizeFor(images.getFirst().getWidth(), images.getFirst().getHeight());
            w = auto.width;
            h = auto.height;
        }
        return new ImageRequest(r.prompt(), w, h, r.n(), r.steps(), r.cfgScale(), r.seed(), r.textEncoder(),
                r.upsample());
    }
}
