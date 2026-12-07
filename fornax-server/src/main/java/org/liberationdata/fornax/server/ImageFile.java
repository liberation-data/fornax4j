package org.liberationdata.fornax.server;

import org.liberationdata.fornax.internal.ExifOrientation;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;

/**
 * An image file sent to {@code POST /v1/images/edits} ({@code image}, or its {@code mask}), checked before anything is
 * decoded or loaded: its type from its first bytes, its size in bytes ({@link FornaxServer#MAX_EDIT_IMAGE_BYTES}), and
 * its size in pixels from its header ({@link FornaxServer#MAX_EDIT_IMAGE_PIXELS}), as a small file can be a vast
 * image. Each refusal is a 400 on the part's field, which names it. A JPEG whose EXIF header says it is stored turned (a
 * phone's picture) is taken the way it is seen ({@link ExifOrientation}): its width and height, and its image decoded.
 *
 * @param param  the form field it came in: {@code image} or {@code mask}, which a refusal names
 * @param format {@code png} or {@code jpeg}, as {@link ImageIO} names its reader
 * @param width  as it is seen, upright
 * @param height as it is seen, upright
 */
record ImageFile(String param, byte[] bytes, String format, int width, int height) {

    /**
     * The part's file, checked.
     *
     * @throws ApiError a 400 on {@code param}: a type other than PNG or JPEG (WebP, which the JDK has no reader for,
     *                  among them), a file over the byte limit, a header that doesn't read, or an image over the pixel
     *                  limit
     */
    static ImageFile of(String param, Multipart.Part part) {
        byte[] b = part.bytes();
        if (b.length > FornaxServer.MAX_EDIT_IMAGE_BYTES)
            throw ApiError.badRequest(param + " is " + b.length + " bytes; an image to edit can be at most "
                    + FornaxServer.MAX_EDIT_IMAGE_BYTES / (1 << 20) + " MB", param);
        String format = format(b);
        if (format == null)
            throw ApiError.badRequest(param + " must be a PNG or JPEG file" + (webp(b) ? ", not WebP, which isn't read "
                    + "here yet: convert it first, e.g. ffmpeg -i in.webp in.png" : ""), param);
        ImageReader reader = reader(format);
        try (var in = ImageIO.createImageInputStream(new ByteArrayInputStream(b))) {
            reader.setInput(in, true, true);
            int w = reader.getWidth(0), h = reader.getHeight(0);   // the header alone: nothing is decoded yet
            if ((long) w * h > FornaxServer.MAX_EDIT_IMAGE_PIXELS)
                throw ApiError.badRequest(param + " is " + w + "x" + h + "; an image to edit can have at most "
                        + FornaxServer.MAX_EDIT_IMAGE_PIXELS / 1_000_000 + " megapixels (4096x4096): scale it down first",
                        param);
            return ExifOrientation.turned(ExifOrientation.of(b)) ? new ImageFile(param, b, format, h, w)
                    : new ImageFile(param, b, format, w, h);
        } catch (IOException | RuntimeException e) {
            if (e instanceof ApiError a) throw a;
            throw unreadable(param, format, e);
        } finally { reader.dispose(); }
    }

    /**
     * The image, decoded and put upright ({@link ExifOrientation}): up to 8 bytes a pixel (a 16-bit PNG with alpha), so
     * the route decodes one request's images at a time.
     *
     * @throws ApiError a 400 on {@link #param} for a file whose header read but whose image doesn't
     */
    BufferedImage decode() {
        ImageReader reader = reader(format);
        try (var in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(in, true, true);
            return ExifOrientation.upright(reader.read(0), ExifOrientation.of(bytes));
        } catch (IOException | RuntimeException e) {
            throw unreadable(param, format, e);
        } finally { reader.dispose(); }
    }

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    /** {@code png} or {@code jpeg} by the file's signature, else null. */
    static String format(byte[] b) {
        if (b.length >= PNG.length && Arrays.equals(b, 0, PNG.length, PNG, 0, PNG.length)) return "png";
        if (b.length >= 3 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8 && (b[2] & 0xff) == 0xff) return "jpeg";
        return null;
    }

    /** Whether the file is a WebP's (a RIFF container of type WEBP). */
    private static boolean webp(byte[] b) {
        return b.length >= 12 && new String(b, 0, 4, StandardCharsets.ISO_8859_1).equals("RIFF")
                && new String(b, 8, 4, StandardCharsets.ISO_8859_1).equals("WEBP");
    }

    private static ImageReader reader(String format) {
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(format);
        if (!readers.hasNext()) throw new IllegalStateException("the JDK has no " + format + " reader");
        return readers.next();
    }

    private static ApiError unreadable(String param, String format, Exception e) {
        String type = format.toUpperCase(java.util.Locale.ROOT);
        return ApiError.badRequest(param + " isn't a " + type + " that can be read (" + e.getMessage() + ")", param);
    }
}
