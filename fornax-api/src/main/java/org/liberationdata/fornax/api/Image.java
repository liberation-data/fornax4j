package org.liberationdata.fornax.api;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * An image an {@link ImageMaker} drew or an {@link ImageEditor} made: a PNG file's bytes, and its size in pixels. PNG
 * rather than a {@code java.awt.image.BufferedImage}, so fornax-api needs no {@code java.desktop}, and because a PNG is
 * what a Fornax4j Server sends: in-process and remote images are the same bytes. Write it to a file as it is, or read
 * it with {@code ImageIO.read(new ByteArrayInputStream(png))}. A chat shows a vision model images of this type too
 * ({@link Message#user(String, java.util.List)}), and an {@link ImageEditor} is given them to edit
 * ({@link ImageEditRequest}): {@link #of} makes one from a PNG file's bytes.
 */
public record Image(byte[] png, int width, int height) {
    public Image {
        Objects.requireNonNull(png, "png");
        if (width <= 0 || height <= 0)
            throw new IllegalArgumentException("an image is at least 1x1, not " + width + "x" + height);
    }

    /**
     * A PNG file's bytes as an image, its size read from its header (IHDR): to show a vision model a PNG from a file.
     *
     * @throws IllegalArgumentException for bytes that don't start as a PNG does
     */
    public static Image of(byte[] png) {
        ByteBuffer b = ByteBuffer.wrap(png);   // big-endian, as PNG is
        if (png.length < 24 || b.getLong(0) != 0x89504E470D0A1A0AL || b.getInt(12) != 0x49484452   // the signature, "IHDR"
                || b.getInt(16) <= 0 || b.getInt(20) <= 0)
            throw new IllegalArgumentException("not a PNG: its bytes don't start with a PNG's signature and header");
        return new Image(png, b.getInt(16), b.getInt(20));
    }
}
