package org.liberationdata.fornax.sd.internal;

import org.liberationdata.fornax.api.Image;
import org.liberationdata.fornax.api.ImageRequest;

import java.awt.image.BufferedImage;
import java.util.List;

/**
 * Images edited by fornax-sd's in-process provider ({@link org.liberationdata.fornax.sd.DiffusionProvider}), for
 * Fornax4j Server's {@code POST /v1/images/edits}, on that provider's pool and {@code close()}: the server reaches every
 * engine through a provider, so that its models load, unload and are pinned as every route's are. fornax-api has no
 * interface for editing an image yet ({@link org.liberationdata.fornax.api.Capability#IMAGE_EDIT} has none), so the
 * server calls this one.
 *
 * <p>Here rather than in fornax-api or fornax-core, which can't name {@link BufferedImage}: fornax-api needs no
 * {@code java.desktop}, and the images are decoded before they reach the engine.
 *
 * <p><b>Not API.</b> Internal plumbing between Fornax4j's own modules, public only because the server is another module.
 * Don't build on it: it may change or go in any release. Applications edit with
 * {@link org.liberationdata.fornax.sd.DiffusionModel}'s {@code Request.withRefImages}.
 */
public interface ImageEdits {

    /**
     * The images the catalogue image set by this name makes of {@code images} as the request's prompt says, in order of
     * their seeds: each image drawn with all of them as its reference images, at the request's size. A reference larger
     * than an image the set makes ({@link org.liberationdata.fornax.api.internal.Requests#MAX_IMAGE_PIXELS}) is scaled
     * down first, keeping its shape.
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
}
